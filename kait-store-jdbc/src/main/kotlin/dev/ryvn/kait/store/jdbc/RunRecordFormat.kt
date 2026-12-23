@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

// kait-core and kait-store-jdbc hold this file with only the package line different (RunRecordFormatCopyTest).

/** Layout of a run record this version writes and reads. */
internal const val RUN_RECORD_FORMAT: Long = 1L

/** The tool call transition table a record's `tool.moved` events follow: [recordedMoves]. */
internal const val RUN_RECORD_TABLE: Long = 1L

/** The record holds every event since the run was created. */
internal const val COVERAGE_FROM_CREATION: String = "fromCreation"

/** The run was written before its store kept records: what happened before the migration is not in the record. */
internal const val COVERAGE_LEGACY: String = "legacyPrefixMissing"

private const val COVERAGE_GAP: String = "gap"

/** The events at which one run's record is full: it refuses what starts more work and still takes the end of a started step and the finish. */
internal const val MAX_RUN_EVENTS: Long = 100_000L

private enum class FieldType {
    Count, Positive, Flag, Uuid, OpAlias, ApprovalAlias, KeyAlias, Code, Status, Target, Source, State, Event, Outcome, ChildRun, Tool,
    ChildStep,
}

/** Every field an event may carry, with what it holds, in the order a record shows them. */
private val fieldTypes: Map<String, FieldType> = linkedMapOf(
    "op" to FieldType.OpAlias,
    "approval" to FieldType.ApprovalAlias,
    "within" to FieldType.OpAlias,
    "key" to FieldType.KeyAlias,
    "call" to FieldType.Uuid,
    "traversal" to FieldType.Uuid,
    "childRecordId" to FieldType.Uuid,
    "childRun" to FieldType.ChildRun,
    "tool" to FieldType.Tool,
    "childStep" to FieldType.ChildStep,
    "version" to FieldType.Count,
    "epoch" to FieldType.Count,
    "step" to FieldType.Count,
    "index" to FieldType.Count,
    "write" to FieldType.Flag,
    "attempt" to FieldType.Positive,
    "target" to FieldType.Target,
    "from" to FieldType.State,
    "event" to FieldType.Event,
    "to" to FieldType.State,
    "outcome" to FieldType.Outcome,
    "code" to FieldType.Code,
    "status" to FieldType.Status,
    "durationMs" to FieldType.Count,
    "delayMs" to FieldType.Count,
    "source" to FieldType.Source,
    "inputTokens" to FieldType.Count,
    "outputTokens" to FieldType.Count,
)

/** Fields whose value the store maps from a private source key to a per-run alias. */
private val aliasPrefixes: Map<String, String> = mapOf("op" to "o", "approval" to "a", "within" to "o", "key" to "k")

/** The alias field whose source keys and numbers [field] shares: `within` names an operation as `op` does. */
internal fun aliasSpace(field: String): String = if (field == "within") "op" else field

/** One kind of event: the fields it must and may carry, and whether only the store records it, with the change it describes. */
private class EventKind(val required: Set<String>, val optional: Set<String> = emptySet(), val byStore: Boolean = false)

private fun storeKind(vararg required: String, optional: Set<String> = emptySet()) = EventKind(required.toSet(), optional, byStore = true)

private val eventKinds: Map<String, EventKind> = mapOf(
    "run.created" to storeKind("version", optional = setOf("epoch")),
    "run.resumed" to storeKind("version"),
    "run.paused" to storeKind("version"),
    "run.checkpoint" to storeKind("version"),
    "run.finished" to storeKind("version"),
    "run.returned" to EventKind(setOf("version")),
    "run.failed" to EventKind(setOf("version", "code")),
    "run.cancelled" to EventKind(setOf("version", "code")),
    "model.started" to EventKind(setOf("call", "step")),
    "model.completed" to EventKind(setOf("call", "step"), setOf("inputTokens", "outputTokens")),
    "model.failed" to EventKind(setOf("call", "step", "code")),
    "attempt.started" to EventKind(setOf("call", "attempt", "target")),
    "attempt.completed" to EventKind(setOf("call", "attempt", "target", "durationMs")),
    "attempt.failed" to EventKind(setOf("call", "attempt", "target", "durationMs", "code"), setOf("status")),
    "retry.scheduled" to EventKind(setOf("call", "attempt", "delayMs", "source", "code")),
    "retry.abandoned" to EventKind(setOf("call", "attempt")),
    "tool.proposed" to EventKind(setOf("op", "call", "traversal", "write"), setOf("step", "index", "within")),
    "tool.moved" to EventKind(setOf("op", "call", "traversal", "from", "event", "to"), setOf("outcome", "key")),
    "tool.replayed" to EventKind(setOf("op", "call", "outcome")),
    "tool.substituted" to EventKind(setOf("op", "call", "outcome")),
    "approval.requested" to storeKind("op", "approval", "version"),
    "approval.approved" to storeKind("op", "approval", "version"),
    "approval.denied" to storeKind("op", "approval", "version"),
    "approval.expired" to storeKind("op", "approval", "version"),
    "approval.used" to storeKind("op", "approval", "version"),
    "step.started" to storeKind("op", "version", "write"),
    "step.completed" to storeKind("op", "version", "write"),
    "step.failed" to storeKind("op", "version", "write"),
    "lease.acquired" to storeKind("epoch"),
    "lease.lost" to storeKind("epoch"),
    "lease.released" to storeKind("epoch"),
    "error.raised" to EventKind(setOf("code"), setOf("op", "call")),
    "child.linked" to EventKind(setOf("op", "childRecordId")),
    "child.returned" to EventKind(setOf("op", "childRecordId")),
    "child.write" to EventKind(setOf("op", "childRecordId", "childRun", "tool", "childStep", "outcome")),
)

/**
 * Table 1, the tool call transitions of docs/tool-operation-states.md frozen as a record reads them, starred moves
 * included: from, event, to. A changed table gets a new number and its own reader.
 */
internal val recordedMoves: Set<Triple<String, String, String>> = listOf(
    "Proposed Refused Denied", "Proposed GateDenied Denied", "Proposed GateAllowed Authorized",
    "Proposed ApprovalNeeded AwaitingApproval", "Proposed EndedCancelled Cancelled", "Proposed EndedFailed Failed",
    "Proposed EndedUnknown Unknown", "AwaitingApproval ApprovalGranted Authorized", "AwaitingApproval ApprovalEdited Authorized",
    "AwaitingApproval ApprovalDenied Rejected", "AwaitingApproval ApprovalExpired Expired",
    "AwaitingApproval ReplayedCompleted Confirmed", "AwaitingApproval ReplayedFailed Failed",
    "AwaitingApproval ReplayedRejected Rejected", "AwaitingApproval EndedCancelled Cancelled",
    "AwaitingApproval EndedFailed Failed", "AwaitingApproval EndedUnknown Unknown", "Authorized HandlerCalled Executing",
    "Authorized AnsweredWithoutHandler Substituted", "Authorized ApprovalExpired Expired", "Authorized EndedRejected Denied",
    "Authorized EndedCancelled Cancelled", "Authorized EndedFailed Failed", "Authorized EndedUnknown Unknown",
    "Executing EndedCompleted Confirmed", "Executing EndedFailed Failed", "Executing EndedUnknown Unknown",
    "Executing EndedCancelled Cancelled", "Executing EndedRejected Denied",
).map { move -> move.split(' ').let { Triple(it[0], it[1], it[2]) } }.toSet()

/** The states of table 1 that never change again. */
internal val recordedTerminalStates: Set<String> =
    setOf("Denied", "Rejected", "Expired", "Substituted", "Confirmed", "Failed", "Unknown", "Cancelled")

private val recordedStates: Set<String> = recordedMoves.flatMap { listOf(it.first, it.third) }.toSet()

private val recordedEvents: Set<String> = recordedMoves.map { it.second }.toSet()

/** The outcome a call reports in each terminal state of table 1; Substituted reports its middleware's. */
private val outcomeOfState: Map<String, String> = mapOf(
    "Denied" to "Rejected", "Rejected" to "Rejected", "Expired" to "Rejected", "Confirmed" to "Completed",
    "Failed" to "Failed", "Unknown" to "Unknown", "Cancelled" to "Cancelled",
)

private val outcomes: Set<String> = setOf("Completed", "Failed", "Rejected", "Unknown", "Cancelled")

private val kaitCode = Regex("KAIT-E[0-9]{3}")

private val codeWords: Set<String> = setOf("CANCELLED", "TIMEOUT", "OTHER")

private val uuidText = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

private val digits = Regex("[0-9]{1,19}")

private val childRunText = Regex("kait:child:v1:[0-9a-f]{64}")

private val toolNameText = Regex("[a-zA-Z0-9_-]{1,64}")

private val childStepText = Regex("tool-call:[0-9]{1,10}:[0-9]{1,10}")

/** Codes of a failure that running the run again may get past: a cancellation, a timeout, a provider or store conflict. */
private val resumableCodes: Set<String> =
    setOf(
        "CANCELLED", "TIMEOUT", "KAIT-E103", "KAIT-E113", "KAIT-E126", "KAIT-E130", "KAIT-E143", "KAIT-E147", "KAIT-E301", "KAIT-E302",
    )

/** The private source key of durable step [step], which the store maps to the step's operation alias. */
internal fun stepSource(step: StepKey): String = "step:" + step.id.replace("%", "%25").replace("@", "%40") + "@" + step.version

/** An event to record: its [kind], its [fields] other than aliases, and the private source key of each alias field. */
internal class RunEventInput(val kind: String, val fields: JsonObject, val refs: Map<String, String>)

/** The store's own event [kind] with [fields] (Long, Int, Boolean or String values; nulls left out) and alias [refs]. */
internal fun storeFact(kind: String, vararg fields: Pair<String, Any?>, refs: Map<String, String> = emptyMap()): RunEventInput =
    RunEventInput(
        kind,
        JsonObject(
            fields.mapNotNull { (key, value) ->
                when (value) {
                    null -> null
                    is Long -> key to JsonPrimitive(value)
                    is Int -> key to JsonPrimitive(value.toLong())
                    is Boolean -> key to JsonPrimitive(value)
                    is String -> key to JsonPrimitive(value)
                    else -> throw IllegalArgumentException("A run event field holds a number, a flag or text, not ${value::class}.")
                }
            }.toMap(),
        ),
        refs,
    )

/** The event a store records for a change of step [step] to [kind] with [payload] at run [version]; a read step's end is no write. */
internal fun stepFact(kind: String, step: StepKey, payload: JsonElement, version: Long): RunEventInput = storeFact(
    kind, "version" to version, "write" to (kind == "step.started" || !isReadStepEnd(payload)), refs = mapOf("op" to stepSource(step)),
)

/** Whether [payload] is the end of a `readStep`, which is marked as one, there being no intent to tell it by. */
internal fun isReadStepEnd(payload: JsonElement?): Boolean =
    payload is JsonObject && payload["v"] == JsonPrimitive(1) && payload["kind"] == JsonPrimitive(READ_KIND)

/** The kind in the payload of a read step's end. */
internal const val READ_KIND: String = "read"

/** The event a store records for approval [approvalId] of step [step] at run [version]. */
internal fun approvalFact(kind: String, step: StepKey, approvalId: String, version: Long): RunEventInput =
    storeFact(kind, "version" to version, refs = mapOf("op" to stepSource(step), "approval" to approvalId))

/** The event a store records for a save of the run from [previous] (null: created) to [next] at [version]. */
internal fun saveFact(previous: RunStatus?, next: RunStatus, version: Long, epoch: Long?): RunEventInput = when {
    previous == null -> storeFact("run.created", "version" to version, "epoch" to epoch)
    next == RunStatus.Finished -> storeFact("run.finished", "version" to version)
    next == RunStatus.Waiting && previous != RunStatus.Waiting -> storeFact("run.paused", "version" to version)
    next == RunStatus.Running && previous == RunStatus.Waiting -> storeFact("run.resumed", "version" to version)
    else -> storeFact("run.checkpoint", "version" to version)
}

/** The alias text for the [number]th source key of alias field [field] in one run, such as `o1` for the first operation. */
internal fun runRecordAlias(field: String, number: Long): String =
    (aliasPrefixes[field] ?: throw IllegalArgumentException("$field is not an alias field.")) + number

/** The alias fields [input] refers to, which the store maps before it records the event. */
internal fun aliasFields(input: RunEventInput): Set<String> = input.refs.keys

/**
 * Reads [event], given to appendRunEvent as [eventId], as `{"v":1,"kind":...,"data":{...},"refs":{...}}`: a kind the
 * runtime records, its fields in `data`, and for each alias field, such as `op`, the private source key in `refs`, which
 * the store maps to an alias. Anything else throws [KaitConfigurationException] KAIT-E228, which never repeats a value it refused.
 */
internal fun runEventInput(runId: String, eventId: String, event: JsonObject): RunEventInput {
    fun refuse(what: String): Nothing = throw recordRefused(runId, what)
    if (!uuidText.matches(eventId)) refuse("its event id is not a lowercase UUID such as UUID.randomUUID().toString()")
    if (event.keys != setOf("v", "kind", "data", "refs")) refuse("it is not {\"v\":1,\"kind\":...,\"data\":{...},\"refs\":{...}}")
    if ((event["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull != 1L) refuse("its v is not 1")
    val kindName = (event["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val kind = kindName?.let(eventKinds::get) ?: refuse("its kind is not one of the run event kinds")
    if (kind.byStore) refuse("kind $kindName is recorded only by the store, with the change it describes")
    val data = event["data"] as? JsonObject ?: refuse("its data is not an object")
    val refsObject = event["refs"] as? JsonObject ?: refuse("its refs is not an object")
    val refs = refsObject.mapValues { (key, value) ->
        if (key !in aliasPrefixes) refuse("refs names $key, which is not an alias field")
        (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() && it.content.length <= 4096 }?.content
            ?: refuse("refs.$key is not a source key of 1 to 4096 characters")
    }
    data.keys.firstOrNull { it in aliasPrefixes }?.let { refuse("data holds alias field $it, which goes in refs") }
    val input = RunEventInput(kindName, data, refs)
    checkFields(kindName, kind, data, refs.keys)?.let { refuse(it) }
    return input
}

/** Why [fields] plus the alias fields [aliased] do not fit [kind], or null when they do. */
private fun checkFields(kindName: String, kind: EventKind, fields: JsonObject, aliased: Set<String>): String? {
    val present = fields.keys + aliased
    present.firstOrNull { it !in kind.required && it !in kind.optional }?.let { return "kind $kindName has no field $it" }
    kind.required.firstOrNull { it !in present }?.let { return "kind $kindName needs field $it" }
    fields.entries.firstOrNull { (key, value) -> !fits(fieldTypes.getValue(key), value) }?.let { return "field ${it.key} of kind $kindName is not ${describe(fieldTypes.getValue(it.key))}" }
    if (kindName == "tool.moved") {
        val move = Triple(text(fields["from"]), text(fields["event"]), text(fields["to"]))
        if (move !in recordedMoves) return "tool.moved names a move transition table $RUN_RECORD_TABLE does not have"
        val outcome = fields["outcome"]?.let(::text)
        if (outcome != null && outcome != outcomeOfState[move.third]) return "tool.moved names an outcome its state does not have"
    }
    return null
}

private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun fits(type: FieldType, value: JsonElement): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    if (primitive is JsonNull) return false
    fun number(): Long? = primitive.takeIf { !it.isString && digits.matches(it.content) }?.longOrNull
    fun word(): String? = primitive.takeIf { it.isString }?.content
    return when (type) {
        FieldType.Count -> number() != null
        FieldType.Positive -> (number() ?: 0L) >= 1L
        FieldType.Flag -> !primitive.isString && primitive.booleanOrNull != null
        FieldType.Uuid -> word()?.let(uuidText::matches) == true
        FieldType.OpAlias -> word()?.let { Regex("o[1-9][0-9]{0,17}").matches(it) } == true
        FieldType.ApprovalAlias -> word()?.let { Regex("a[1-9][0-9]{0,17}").matches(it) } == true
        FieldType.KeyAlias -> word()?.let { Regex("k[1-9][0-9]{0,17}").matches(it) } == true
        FieldType.Code -> word()?.let { kaitCode.matches(it) || it in codeWords } == true
        FieldType.Status -> number()?.let { it in 100L..599L } == true
        FieldType.Target -> word() in setOf("model", "tool")
        FieldType.Source -> word() in setOf("policy", "header")
        FieldType.State -> word() in recordedStates
        FieldType.Event -> word() in recordedEvents
        FieldType.Outcome -> word() in outcomes
        FieldType.ChildRun -> word()?.let(childRunText::matches) == true
        FieldType.Tool -> word()?.let(toolNameText::matches) == true
        FieldType.ChildStep -> word()?.let(childStepText::matches) == true
    }
}

private fun describe(type: FieldType): String = when (type) {
    FieldType.Count -> "a whole number of 0 or more"
    FieldType.Positive -> "a whole number of 1 or more"
    FieldType.Flag -> "true or false"
    FieldType.Uuid -> "a lowercase UUID"
    FieldType.OpAlias -> "an operation alias"
    FieldType.ApprovalAlias -> "an approval alias"
    FieldType.KeyAlias -> "an idempotency key alias"
    FieldType.Code -> "a KAIT-E code, CANCELLED, TIMEOUT or OTHER"
    FieldType.Status -> "an HTTP status from 100 to 599"
    FieldType.Target -> "model or tool"
    FieldType.Source -> "policy or header"
    FieldType.State -> "a state of transition table $RUN_RECORD_TABLE"
    FieldType.Event -> "an event of transition table $RUN_RECORD_TABLE"
    FieldType.Outcome -> "Completed, Failed, Rejected, Unknown or Cancelled"
    FieldType.ChildRun -> "the id of a child run"
    FieldType.Tool -> "a tool name"
    FieldType.ChildStep -> "the step id of a turn's tool call"
}

/** The payload a store keeps for [input] once its alias fields are mapped to [aliases]: kind first, then fields in order. */
internal fun storedRunEvent(input: RunEventInput, aliases: Map<String, String>): JsonObject {
    val values = HashMap<String, JsonElement>(input.fields)
    aliases.forEach { (field, alias) -> values[field] = JsonPrimitive(alias) }
    val ordered = LinkedHashMap<String, JsonElement>()
    ordered["kind"] = JsonPrimitive(input.kind)
    fieldTypes.keys.forEach { key -> values[key]?.let { ordered[key] = it } }
    return JsonObject(ordered)
}

/** True when stored payload [payload] says the record is sealed: the run finished. */
internal fun sealsRecord(payload: JsonObject): Boolean = text(payload["kind"]) == "run.finished"

/** One event as a store keeps it: its sequence, the store's time in epoch milliseconds, and its payload. */
internal class StoredRunEvent(val seq: Long, val atMs: Long, val payload: JsonObject)

/**
 * What the store reads at its own time beside the events: a live run lease ([leaseLive]), a started step whose
 * approval lease has not ended ([stepLeaseLive]), a pending approval that has not expired ([awaitingDecision]), and
 * whether the run is finished ([runFinished]), which a run finished before its store kept records shows only there.
 */
internal class RecordLiveness(
    val leaseLive: Boolean,
    val stepLeaseLive: Boolean,
    val awaitingDecision: Boolean,
    val runFinished: Boolean = false,
)

/** Epoch milliseconds of the store's time, a time before 1970 read as 0. */
internal fun recordTime(epochMillis: Long): Long = maxOf(0L, epochMillis)

/**
 * The record of run [runId] as runRecord returns it: the summary first, then format, table, record id, coverage, the
 * last sequence (`through`, -1 when empty) and the events in sequence order. Throws KAIT-E228 naming the first event
 * that does not replay.
 */
internal fun runRecordJson(
    runId: String,
    recordId: String,
    coverage: String,
    events: List<StoredRunEvent>,
    live: RecordLiveness,
): JsonObject {
    val body = LinkedHashMap<String, JsonElement>()
    body["format"] = JsonPrimitive(RUN_RECORD_FORMAT)
    body["table"] = JsonPrimitive(RUN_RECORD_TABLE)
    body["recordId"] = JsonPrimitive(recordId)
    body["coverage"] = JsonPrimitive(coverage)
    body["through"] = JsonPrimitive(events.lastOrNull()?.seq ?: -1L)
    body["events"] = JsonArray(
        events.map { event ->
            val shown = LinkedHashMap<String, JsonElement>()
            shown["seq"] = JsonPrimitive(event.seq)
            shown["atMs"] = JsonPrimitive(event.atMs)
            shown.putAll(event.payload)
            JsonObject(shown)
        },
    )
    val replay = replayRunRecord(runId, JsonObject(body))
    val record = LinkedHashMap<String, JsonElement>()
    record["summary"] = replay.summary(live)
    record.putAll(body)
    return JsonObject(record)
}

/** What replaying a record found: the facts the summary is built from. */
internal class RunRecordReplay(
    val coverage: String,
    val uncertain: List<String>,
    val lastCode: String?,
    val sealed: Boolean,
    val open: Boolean,
    val failedWith: String?,
    val stepFailed: Boolean,
    val waiting: Boolean,
    val childWrites: List<JsonObject> = emptyList(),
) {
    /**
     * The summary: [uncertain] writes first (reconcile, or wait while their work may be live), then a finished run
     * (done), live work (wait), missing coverage (inspect), work no segment ended (resume), a pending approval (decide), a
     * failed segment (resume, or inspect for a failure running again repeats: its code, or a durable step recorded failed,
     * [stepFailed]), a run waiting (resume), and otherwise a segment that returned (done). [uncertain] names a call to a
     * child agent while a write below it is; [childWrites] then says which run, tool and step to reconcile.
     */
    fun summary(live: RecordLiveness): JsonObject {
        val liveWork = live.leaseLive || live.stepLeaseLive
        val failure = failedWith
        val (status, next) = when {
            uncertain.isNotEmpty() -> if (liveWork) "running" to "wait" else "incomplete" to "reconcile"
            sealed || live.runFinished -> "finished" to "done"
            liveWork -> "running" to "wait"
            coverage != COVERAGE_FROM_CREATION -> "incomplete" to "inspect"
            open -> "incomplete" to "resume"
            live.awaitingDecision -> "paused" to "decide"
            failure != null -> "failed" to if (failure in resumableCodes && !stepFailed) "resume" else "inspect"
            waiting -> "paused" to "resume"
            else -> "returned" to "done"
        }
        val summary = LinkedHashMap<String, JsonElement>()
        summary["status"] = JsonPrimitive(status)
        summary["lastCode"] = lastCode?.let(::JsonPrimitive) ?: JsonNull
        summary["next"] = JsonPrimitive(next)
        summary["uncertain"] = JsonArray(uncertain.map(::JsonPrimitive))
        if (childWrites.isNotEmpty()) summary["childWrites"] = JsonArray(childWrites)
        return JsonObject(summary)
    }
}

private class Traversal(val op: String, val call: String, val write: Boolean, val within: String?) {
    var state = "Proposed"
    var key: String? = null
    var executed = false
}

private class CallTrack(val target: String) {
    var attempts = 0L
    var open = false
    var ended = false
}

private class OpTrack(val firstStart: Long) {
    var stepped = false
    var stepOpen = false
    val childWrites = HashSet<String>()
}

/**
 * Checks [record] the way a reader trusts it, without running anything: format and table, sequences from 0 with no
 * gap, every event of a known kind with its fields, each traversal starting Proposed once and moving only by table 1
 * from its current state, never after a terminal one, attempts numbered from 1 per call, and each step started at most
 * once. A write call that reached its handler is uncertain until it ends with an outcome other than Unknown, a call with
 * the same idempotency key completes, or the durable step it ran within ends; a repeat that failed or was refused says
 * nothing about it. Returns what the summary needs, or throws KAIT-E228 naming the first event that fails.
 */
internal fun replayRunRecord(runId: String, record: JsonObject): RunRecordReplay {
    fun unreadable(what: String): Nothing = throw recordUnreadable(runId, what)
    val format = (record["format"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    val table = (record["table"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    if (format != RUN_RECORD_FORMAT) unreadable("it is in format ${record["format"]}, and this version reads format $RUN_RECORD_FORMAT")
    if (table != RUN_RECORD_TABLE) unreadable("its moves follow table ${record["table"]}, and this version reads table $RUN_RECORD_TABLE")
    val coverage = text(record["coverage"])
        ?.takeIf { it == COVERAGE_FROM_CREATION || it == COVERAGE_LEGACY || it == COVERAGE_GAP }
        ?: unreadable("its coverage is not fromCreation, legacyPrefixMissing or gap")
    val events = record["events"] as? JsonArray ?: unreadable("its events are not an array")
    val traversals = HashMap<String, Traversal>()
    val calls = HashMap<String, CallTrack>()
    val ops = LinkedHashMap<String, OpTrack>()
    val openWrites = HashSet<Traversal>()
    val startedSteps = HashSet<String>()
    val failedSteps = HashSet<String>()
    // A failed write call or a denied approval is read back as a tool result, so running again goes on after it.
    val toolOps = HashSet<String>()
    val approvals = HashMap<String, String>()
    val openChildWrites = LinkedHashMap<String, JsonObject>()
    var lastCode: String? = null
    var sealed = false
    var workSinceExit = false
    var failedWith: String? = null
    var waiting = false
    events.forEachIndexed { position, element ->
        val seq = position.toLong()
        fun bad(what: String): Nothing = unreadable("event $seq $what")
        val event = element as? JsonObject ?: bad("is not an object")
        if ((event["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull != seq) bad("is not at sequence $seq: a sequence is missing or repeated")
        if ((event["atMs"] as? JsonPrimitive)?.takeIf { !it.isString && digits.matches(it.content) }?.longOrNull == null) bad("has no time")
        if (sealed) bad("follows run.finished")
        val kindName = text(event["kind"]) ?: bad("has no kind")
        val kind = eventKinds[kindName] ?: bad("is of kind $kindName, which format $RUN_RECORD_FORMAT does not have")
        val fields = JsonObject(event.filterKeys { it != "seq" && it != "atMs" && it != "kind" })
        val aliasValues = fields.filterKeys { it in aliasPrefixes }
        aliasValues.entries.firstOrNull { (key, value) -> !fits(fieldTypes.getValue(key), value) }?.let { bad("has a field ${it.key} that is not an alias") }
        checkFields(kindName, kind, JsonObject(fields.filterKeys { it !in aliasPrefixes }), aliasValues.keys)?.let { bad(it) }
        fun field(key: String): String? = text(fields[key])
        fun number(key: String): Long = (fields[key] as? JsonPrimitive)?.longOrNull ?: bad("has no $key")
        val code = field("code")
        var work = true
        when (kindName) {
            "run.created" -> if (seq != 0L || coverage != COVERAGE_FROM_CREATION) bad("creates the run after its record began")
            "run.paused" -> waiting = true
            "run.resumed" -> waiting = false
            "run.checkpoint" -> Unit
            "run.finished" -> {
                sealed = true
                work = false
            }
            "run.returned", "run.failed", "run.cancelled" -> {
                work = false
                workSinceExit = false
                failedWith = if (kindName == "run.returned") null else code
            }
            "model.started" -> {
                val call = field("call")!!
                if (call in calls) bad("starts call $call again")
                calls[call] = CallTrack("model")
            }
            "model.completed", "model.failed" -> {
                val track = calls[field("call")] ?: bad("ends a model call that did not start")
                if (track.target != "model" || track.ended) bad("ends a model call that is not open")
                track.ended = true
            }
            "attempt.started" -> {
                val track = calls[field("call")] ?: bad("starts an attempt of a call that did not start")
                if (track.target != field("target") || track.open || track.ended) bad("starts an attempt its call cannot have now")
                if (number("attempt") != track.attempts + 1) bad("numbers its attempt ${number("attempt")}, not ${track.attempts + 1}")
                track.attempts++
                track.open = true
            }
            "attempt.completed", "attempt.failed" -> {
                val track = calls[field("call")] ?: bad("ends an attempt of a call that did not start")
                if (!track.open || number("attempt") != track.attempts || track.target != field("target")) bad("ends an attempt that is not open")
                track.open = false
            }
            "retry.scheduled", "retry.abandoned" -> if (field("call") !in calls) bad("retries a call that did not start")
            "tool.proposed" -> {
                val traversal = field("traversal")!!
                val call = field("call")!!
                if (traversal in traversals || call in calls) bad("proposes a call or traversal again")
                toolOps += field("op")!!
                traversals[traversal] = Traversal(field("op")!!, call, (fields["write"] as JsonPrimitive).booleanOrNull == true, field("within"))
                calls[call] = CallTrack("tool")
            }
            "tool.moved" -> {
                val traversal = traversals[field("traversal")] ?: bad("moves a traversal that was not proposed")
                if (traversal.op != field("op") || traversal.call != field("call")) bad("moves a traversal under another operation or call")
                if (traversal.state in recordedTerminalStates) bad("moves a traversal that already ended ${traversal.state}")
                if (traversal.state != field("from")) bad("moves from ${field("from")}, but its traversal is ${traversal.state}")
                traversal.state = field("to")!!
                val op = field("op")!!
                if (traversal.state == "Executing") {
                    traversal.executed = true
                    traversal.key = field("key")
                    if (traversal.write) {
                        ops.getOrPut(op) { OpTrack(seq) }
                        openWrites += traversal
                    }
                }
                if (traversal.state == "Unknown" && traversal.executed && traversal.write) openWrites += traversal
                if (traversal.state in recordedTerminalStates && traversal.state != "Unknown") openWrites -= traversal
                if (traversal.state == "Confirmed" && traversal.key != null) openWrites.removeIf { it.key == traversal.key }
            }
            "tool.replayed" -> {
                val call = field("call")!!
                if (call in calls) bad("replays into a call that already started")
                toolOps += field("op")!!
                calls[call] = CallTrack("tool").also { it.ended = true }
            }
            "tool.substituted" -> {
                val call = field("call")
                val traversal = traversals.values.firstOrNull { it.call == call } ?: bad("substitutes a call that was not proposed")
                if (traversal.state != "Substituted" || traversal.op != field("op")) bad("substitutes a call its middleware did not answer")
            }
            "approval.requested" -> {
                val approval = field("approval")!!
                if (approval in approvals) bad("requests approval $approval again")
                approvals[approval] = "requested"
            }
            "approval.approved", "approval.denied", "approval.expired" -> {
                val approval = field("approval")!!
                val before = approvals[approval] ?: "requested".takeIf { coverage != COVERAGE_FROM_CREATION }
                if (before != "requested") bad("decides approval $approval, which is not pending")
                approvals[approval] = kindName.substringAfter('.')
                work = false
            }
            "approval.used" -> {
                val approval = field("approval")!!
                val before = approvals[approval] ?: "approved".takeIf { coverage != COVERAGE_FROM_CREATION }
                if (before != "approved" && before != "used") bad("uses approval $approval, which is not approved")
                approvals[approval] = "used"
            }
            "step.started" -> {
                val op = field("op")!!
                if (!startedSteps.add(op)) bad("starts step $op a second time")
                ops.getOrPut(op) { OpTrack(seq) }.apply {
                    stepped = true
                    stepOpen = true
                }
            }
            "step.completed", "step.failed" -> {
                val op = field("op")!!
                if (kindName == "step.failed") failedSteps += op
                ops[op]?.let {
                    it.stepped = true
                    it.stepOpen = false
                }
                openWrites.removeIf { it.within == op }
            }
            "child.write" -> {
                // The last event of a write tells: Unknown while it may have landed, then what it was reconciled to.
                val write = field("childRun") + " " + field("childStep")
                val track = ops.getOrPut(field("op")!!) { OpTrack(seq) }
                if (field("outcome") == "Unknown") {
                    track.childWrites += write
                    openChildWrites[write] = JsonObject(
                        linkedMapOf("runId" to fields["childRun"]!!, "tool" to fields["tool"]!!, "step" to fields["childStep"]!!),
                    )
                } else {
                    track.childWrites -= write
                    openChildWrites -= write
                }
            }
            "lease.acquired", "lease.lost", "lease.released" -> work = false
            "error.raised" -> {
                val call = field("call")
                if (call != null && call !in calls) bad("names a call that did not start")
            }
        }
        if (code != null && !kindName.startsWith("attempt.") && !kindName.startsWith("retry.")) lastCode = code
        if (work) workSinceExit = true
    }
    val through = (record["through"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    if (through != events.size - 1L) unreadable("through is ${record["through"]}, not the last of its ${events.size} sequences")
    val openCalls = openWrites.mapTo(HashSet()) { it.op }
    val uncertain = ops.entries
        .filter { (alias, op) -> if (op.stepped) op.stepOpen else alias in openCalls || op.childWrites.isNotEmpty() }
        .sortedBy { it.value.firstStart }
        .map { it.key }
    return RunRecordReplay(
        coverage = coverage,
        uncertain = uncertain,
        lastCode = lastCode,
        sealed = sealed,
        open = !sealed && workSinceExit,
        failedWith = failedWith,
        stepFailed = (failedSteps - toolOps).isNotEmpty(),
        waiting = waiting,
        childWrites = openChildWrites.values.toList(),
    )
}

/** KAIT-E228 for an event refused before it was recorded. */
internal fun recordRefused(runId: String, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E228",
    "An event for the record of run '$runId' was not recorded: $what. appendRunEvent takes a new UUID as the event " +
        "id and {\"v\":1,\"kind\":<kind>,\"data\":{<fields>},\"refs\":{<alias field>: <source key>}} with only the " +
        "fields its kind lists in docs/durable-steps.md (What happened to this run?).",
)

/** KAIT-E228 for a stored record this version cannot read, or an event id used before for another event. */
internal fun recordUnreadable(runId: String, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E228",
    "The record of run '$runId' cannot be read: $what. Nothing was renumbered or dropped. A record is changed only " +
        "by its store; read it with the Kait version that wrote it, or restore the store's data from a backup.",
)

/** KAIT-E228 for an event id already recorded with other content. */
internal fun recordConflict(runId: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E228",
    "An event for the record of run '$runId' was not recorded: its event id is already recorded with other content. " +
        "Send each event once under a new UUID; repeat an event id only to send the same event again.",
)

/** IllegalStateException for a run whose record is full at [MAX_RUN_EVENTS] events, so a change that starts more is refused. */
internal fun recordFull(runId: String): IllegalStateException = IllegalStateException(
    "The record of run '$runId' has reached its limit of $MAX_RUN_EVENTS events, so this change was not made. A step " +
        "already started can still be completed, failed or reconciled, and the run can still be finished (saveRun with " +
        "RunStatus.Finished): do that, and continue the work under a new run id.",
)
