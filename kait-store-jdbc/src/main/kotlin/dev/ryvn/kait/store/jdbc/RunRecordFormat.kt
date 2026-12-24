@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

// kait-core and kait-store-jdbc hold this file with only the package line different (RunRecordFormatCopyTest).

/** Layout of a run record this version writes. It reads every one from 1 on, and what is legal in 1 is legal in 2. */
internal const val RUN_RECORD_FORMAT: Long = 2L

/** The tool call transition table the `tool.moved` events this version writes follow; [recordedMoves] has each from 1 on. */
internal const val RUN_RECORD_TABLE: Long = 2L

/** The record holds every event since the run was created. */
internal const val COVERAGE_FROM_CREATION: String = "fromCreation"

/** The run was written before its store kept records: what happened before the migration is not in the record. */
internal const val COVERAGE_LEGACY: String = "legacyPrefixMissing"

private const val COVERAGE_GAP: String = "gap"

/** The events at which one run's record is full: it refuses what starts more work and still takes the end of a started step and the finish. */
internal const val MAX_RUN_EVENTS: Long = 100_000L

private enum class FieldType {
    Count, Positive, Flag, Uuid, OpAlias, ApprovalAlias, KeyAlias, Code, Status, Target, Source, State, Event, Outcome, ChildRun, Tool,
    ChildStep, Tools, Reason, EndedBy, FinishedBy, RunState, Config, Ending,
}

/** Every field an event may carry, with what it holds, in the order a record shows them. */
private val fieldTypes: Map<String, FieldType> = linkedMapOf(
    "op" to FieldType.OpAlias,
    "approval" to FieldType.ApprovalAlias,
    "within" to FieldType.OpAlias,
    "key" to FieldType.KeyAlias,
    "call" to FieldType.Uuid,
    "traversal" to FieldType.Uuid,
    "attemptId" to FieldType.Uuid,
    "childRecordId" to FieldType.Uuid,
    "childRun" to FieldType.ChildRun,
    "tool" to FieldType.Tool,
    "childStep" to FieldType.ChildStep,
    "config" to FieldType.Config,
    "version" to FieldType.Count,
    "epoch" to FieldType.Count,
    "step" to FieldType.Count,
    "index" to FieldType.Count,
    "write" to FieldType.Flag,
    "ownStep" to FieldType.Flag,
    "attempt" to FieldType.Positive,
    "target" to FieldType.Target,
    "from" to FieldType.State,
    "event" to FieldType.Event,
    "to" to FieldType.State,
    "outcome" to FieldType.Outcome,
    "reason" to FieldType.Reason,
    "code" to FieldType.Code,
    "status" to FieldType.Status,
    "durationMs" to FieldType.Count,
    "delayMs" to FieldType.Count,
    "source" to FieldType.Source,
    "inputTokens" to FieldType.Count,
    "outputTokens" to FieldType.Count,
    "toolCalls" to FieldType.Count,
    "offered" to FieldType.Tools,
    "openSteps" to FieldType.Count,
    "by" to FieldType.EndedBy,
    "store" to FieldType.Flag,
    "ending" to FieldType.Ending,
)

/** What a field holds in a kind where it is not what [fieldTypes] says. */
private val fieldTypesOfKind: Map<Pair<String, String>, FieldType> = mapOf(
    ("run.created" to "status") to FieldType.RunState,
    ("run.finished" to "by") to FieldType.FinishedBy,
)

private fun typeOf(kindName: String, field: String): FieldType = fieldTypesOfKind[kindName to field] ?: fieldTypes.getValue(field)

/** Fields whose value the store maps from a private source key to a per-run alias. */
private val aliasPrefixes: Map<String, String> = mapOf("op" to "o", "approval" to "a", "within" to "o", "key" to "k")

/** The alias field whose source keys and numbers [field] shares: `within` names an operation as `op` does. */
internal fun aliasSpace(field: String): String = if (field == "within") "op" else field

/**
 * One kind of event: the fields it must and may carry, those it may carry [since2], format 2, whether only the store
 * records it, with the change it describes, and whether it [names] a document that comes with it in `refs`. [since] is
 * the first format that has the kind.
 */
private class EventKind(
    val required: Set<String>,
    val optional: Set<String> = emptySet(),
    val since2: Set<String> = emptySet(),
    val byStore: Boolean = false,
    val names: Boolean = false,
    val since: Long = 1L,
)

private fun storeKind(vararg required: String, optional: Set<String> = emptySet(), since2: Set<String> = emptySet()) =
    EventKind(required.toSet(), optional, since2, byStore = true)

private val eventKinds: Map<String, EventKind> = mapOf(
    "run.created" to storeKind("version", optional = setOf("epoch"), since2 = setOf("status")),
    "run.resumed" to storeKind("version"),
    "run.paused" to storeKind("version"),
    "run.checkpoint" to storeKind("version"),
    "run.finished" to storeKind("version", since2 = setOf("openSteps", "by")),
    "run.returned" to EventKind(setOf("version")),
    "run.failed" to EventKind(setOf("version", "code")),
    "run.cancelled" to EventKind(setOf("version", "code")),
    CONFIG_USED to EventKind(setOf("config"), names = true, since = 2L),
    "model.started" to EventKind(setOf("call", "step"), since2 = setOf("offered")),
    "model.completed" to EventKind(setOf("call", "step"), setOf("inputTokens", "outputTokens"), since2 = setOf("toolCalls")),
    "model.failed" to EventKind(setOf("call", "step", "code")),
    "attempt.started" to EventKind(setOf("call", "attempt", "target"), since2 = setOf("attemptId")),
    "attempt.completed" to EventKind(setOf("call", "attempt", "target", "durationMs"), since2 = setOf("attemptId")),
    "attempt.failed" to EventKind(setOf("call", "attempt", "target", "durationMs", "code"), setOf("status"), since2 = setOf("attemptId")),
    "retry.scheduled" to EventKind(setOf("call", "attempt", "delayMs", "source", "code"), since2 = setOf("attemptId")),
    "retry.abandoned" to EventKind(setOf("call", "attempt"), since2 = setOf("attemptId")),
    "tool.proposed" to EventKind(setOf("op", "call", "traversal", "write"), setOf("step", "index", "within"), since2 = setOf("ownStep")),
    "tool.moved" to EventKind(setOf("op", "call", "traversal", "from", "event", "to"), setOf("outcome", "key"), since2 = setOf("reason")),
    "tool.replayed" to EventKind(setOf("op", "call", "outcome")),
    "tool.substituted" to EventKind(setOf("op", "call", "outcome")),
    "approval.requested" to storeKind("op", "approval", "version"),
    "approval.approved" to storeKind("op", "approval", "version"),
    "approval.denied" to storeKind("op", "approval", "version"),
    "approval.expired" to storeKind("op", "approval", "version"),
    "approval.used" to storeKind("op", "approval", "version"),
    "step.started" to storeKind("op", "version", "write", since2 = setOf("call")),
    "step.completed" to storeKind("op", "version", "write", since2 = setOf("by")),
    "step.failed" to storeKind("op", "version", "write", since2 = setOf("by")),
    "lease.acquired" to storeKind("epoch"),
    "lease.lost" to storeKind("epoch"),
    "lease.released" to storeKind("epoch"),
    "run.stopRequested" to EventKind(setOf("ending"), byStore = true, since = 2L),
    "error.raised" to EventKind(setOf("code"), setOf("op", "call"), since2 = setOf("store")),
    "child.linked" to EventKind(setOf("op", "childRecordId")),
    "child.returned" to EventKind(setOf("op", "childRecordId")),
    "child.write" to EventKind(setOf("op", "childRecordId", "childRun", "tool", "childStep", "outcome")),
)

/** The kind that says which configuration a start or resume of the run uses, by the hash of the document the store keeps. */
internal const val CONFIG_USED: String = "config.used"

private fun moves(vararg moves: String): Set<Triple<String, String, String>> =
    moves.map { move -> move.split(' ').let { Triple(it[0], it[1], it[2]) } }.toSet()

/**
 * Table 1, the tool call transitions of docs/tool-operation-states.md frozen as a record reads them, starred moves
 * included: from, event, to. A changed table gets a new number and its own reader.
 */
private val movesOfTable1: Set<Triple<String, String, String>> = moves(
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
)

/**
 * The moves of each table by its number. Table 2 is table 1 and two more: a middleware that answers a call whose child
 * agent an earlier process had started, and one that answers a call that waits for a person, which nothing makes yet.
 */
internal val recordedMoves: Map<Long, Set<Triple<String, String, String>>> = mapOf(
    1L to movesOfTable1,
    2L to movesOfTable1 + moves("Executing AnsweredWithoutHandler Substituted", "AwaitingApproval AnsweredWithoutHandler Substituted"),
)

/** The states of every table that never change again. */
internal val recordedTerminalStates: Set<String> =
    setOf("Denied", "Rejected", "Expired", "Substituted", "Confirmed", "Failed", "Unknown", "Cancelled")

private val recordedStates: Set<String> = movesOfTable1.flatMap { listOf(it.first, it.third) }.toSet()

private val recordedEvents: Set<String> = movesOfTable1.map { it.second }.toSet()

/** The outcome a call reports in each terminal state; Substituted reports its middleware's. */
private val outcomeOfState: Map<String, String> = mapOf(
    "Denied" to "Rejected", "Rejected" to "Rejected", "Expired" to "Rejected", "Confirmed" to "Completed",
    "Failed" to "Failed", "Unknown" to "Unknown", "Cancelled" to "Cancelled",
)

private val outcomes: Set<String> = setOf("Completed", "Failed", "Rejected", "Unknown", "Cancelled")

/** Why a call was refused before its handler was called. */
private val refusalReasons: Set<String> =
    setOf("arguments", "unknownTool", "notOffered", "allow", "restriction", "limit", "approval", "stop")

private val finishers: Set<String> = setOf("turn", "finishRun", "expiry", "scope")

private val runStates: Set<String> = RunStatus.entries.map { it.name }.toSet()

private val kaitCode = Regex("KAIT-E[0-9]{3}")

private val codeWords: Set<String> = setOf("CANCELLED", "TIMEOUT", "OTHER")

private val uuidText = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

private val digits = Regex("[0-9]{1,19}")

private val childRunText = Regex("kait:child:v1:[0-9a-f]{64}")

private val configText = Regex("[0-9a-f]{64}")

private val toolNameText = Regex("[a-zA-Z0-9_-]{1,64}")

private val childStepText = Regex("tool-call:[0-9]{1,10}:[0-9]{1,10}")

/** The private source key of durable step [step], which the store maps to the step's operation alias. */
internal fun stepSource(step: StepKey): String = "step:" + step.id.replace("%", "%25").replace("@", "%40") + "@" + step.version

/**
 * An event to record: its [kind], its [fields] other than aliases, the private source key of each alias field, and the
 * [document] a `config.used` names by its hash, which the store keeps beside the record.
 */
internal class RunEventInput(val kind: String, val fields: JsonObject, val refs: Map<String, String>, val document: JsonObject? = null)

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

/**
 * The event a store records for a change of step [step] to [kind] with [payload] at run [version]; the end of a read is no
 * write. A start names the call its intent is of. [ownerEnds] says of an end whether the lease that recorded the start
 * recorded it too, null when the store cannot tell.
 */
internal fun stepFact(
    kind: String,
    step: StepKey,
    payload: JsonElement,
    version: Long,
    ownerEnds: Boolean? = null,
): RunEventInput = storeFact(
    kind,
    "version" to version,
    "write" to (kind == "step.started" || !(isReadStepEnd(payload) || isReadCallEnd(payload))),
    "call" to (payload as? JsonObject)?.get("call")?.let(::text)?.takeIf { kind == "step.started" && uuidText.matches(it) },
    "by" to ownerEnds?.let { if (it) "owner" else "other" },
    refs = mapOf("op" to stepSource(step)),
)

/** Whether [payload] is the end of a `readStep`, which is marked as one, there being no intent to tell it by. */
internal fun isReadStepEnd(payload: JsonElement?): Boolean =
    payload is JsonObject && payload["v"] == JsonPrimitive(1) && payload["kind"] == JsonPrimitive(READ_KIND)

/** Whether [payload] is the end of a tool call that only read: it names its tool, as no start does, and it was not refused. */
internal fun isReadCallEnd(payload: JsonElement?): Boolean =
    payload is JsonObject && payload["v"] == JsonPrimitive(1) && text(payload["tool"]) != null && text(payload["text"]) != null &&
        (payload["outcome"] == JsonPrimitive("completed") || payload["outcome"] == JsonPrimitive("failed"))

/** The kind in the payload of a read step's end. */
internal const val READ_KIND: String = "read"

/** The event a store records for approval [approvalId] of step [step] at run [version]. */
internal fun approvalFact(kind: String, step: StepKey, approvalId: String, version: Long): RunEventInput =
    storeFact(kind, "version" to version, refs = mapOf("op" to stepSource(step), "approval" to approvalId))

/**
 * The event a store records for a save of the run from [previous] (null: created) to [next] with [state] at [version].
 * The finish says how many steps have a start and no end, [openSteps], and who finished the run.
 */
internal fun saveFact(
    previous: RunStatus?,
    next: RunStatus,
    version: Long,
    epoch: Long? = null,
    state: JsonElement = JsonNull,
    openSteps: Long? = null,
): RunEventInput = when {
    previous == null -> storeFact("run.created", "version" to version, "epoch" to epoch, "status" to next.name)
    next == RunStatus.Finished -> storeFact("run.finished", "version" to version, "openSteps" to openSteps, "by" to finishedBy(state))
    next == RunStatus.Waiting && previous != RunStatus.Waiting -> storeFact("run.paused", "version" to version)
    next == RunStatus.Running && previous == RunStatus.Waiting -> storeFact("run.resumed", "version" to version)
    else -> storeFact("run.checkpoint", "version" to version)
}

/** Who finished a run that finished with [state]: a turn, what ended the turn for good, or else the application of a run scope. */
private fun finishedBy(state: JsonElement): String? {
    val turn = (state as? JsonObject)?.takeIf { "kaitTurn" in it } ?: return "scope"
    return when (text(turn["phase"])) {
        "finished" -> "turn"
        "abandoned" -> text(turn["by"])?.takeIf { it == "finishRun" || it == "expiry" }
        else -> null
    }
}

/** The alias text for the [number]th source key of alias field [field] in one run, such as `o1` for the first operation. */
internal fun runRecordAlias(field: String, number: Long): String =
    (aliasPrefixes[field] ?: throw IllegalArgumentException("$field is not an alias field.")) + number

/** The alias fields [input] refers to, which the store maps before it records the event. */
internal fun aliasFields(input: RunEventInput): Set<String> = input.refs.keys

/**
 * Reads [event], given to appendRunEvent as [eventId], as `{"v":1,"kind":...,"data":{...},"refs":{...}}`: a kind the
 * runtime records, its fields in `data`, and for each alias field, such as `op`, the private source key in `refs`, which
 * the store maps to an alias. A `config.used` has the document of its hash in `refs`, as `config`. Anything else throws [KaitConfigurationException] KAIT-E228, which never repeats a value it refused.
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
    val document = if (kind.names) refsObject["config"] as? JsonObject else null
    if (kind.names && document == null) refuse("refs.config is not the document its config is the hash of")
    val refs = refsObject.filterKeys { !kind.names || it != "config" }.mapValues { (key, value) ->
        if (key !in aliasPrefixes) refuse("refs names $key, which is not an alias field")
        (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() && it.content.length <= 4096 }?.content
            ?: refuse("refs.$key is not a source key of 1 to 4096 characters")
    }
    data.keys.firstOrNull { it in aliasPrefixes }?.let { refuse("data holds alias field $it, which goes in refs") }
    checkFields(kindName, kind, data, refs.keys, RUN_RECORD_FORMAT, RUN_RECORD_TABLE)?.let { refuse(it) }
    if (document != null && configOf(document) != text(data["config"])) refuse("refs.config is not the document its config is the hash of")
    return RunEventInput(kindName, data, refs, document)
}

/** The hash a `config.used` names [document] by: 64 hex digits, of its JSON with sorted keys and no whitespace. */
internal fun configOf(document: JsonObject): String = canonicalArgumentsHash(document).removePrefix("sha256:")

/** Why [fields] plus the alias fields [aliased] do not fit [kind] in a record of [format] and [table], or null when they do. */
private fun checkFields(kindName: String, kind: EventKind, fields: JsonObject, aliased: Set<String>, format: Long, table: Long): String? {
    val present = fields.keys + aliased
    present.firstOrNull { it !in kind.required && it !in kind.optional && (format < 2L || it !in kind.since2) }
        ?.let { return "kind $kindName has no field $it" }
    kind.required.firstOrNull { it !in present }?.let { return "kind $kindName needs field $it" }
    fields.entries.firstOrNull { (key, value) -> !fits(typeOf(kindName, key), value) }
        ?.let { return "field ${it.key} of kind $kindName is not ${describe(typeOf(kindName, it.key))}" }
    if (kindName == "tool.moved") {
        val move = Triple(text(fields["from"]), text(fields["event"]), text(fields["to"]))
        if (move !in recordedMoves.getValue(table)) return "tool.moved names a move transition table $table does not have"
        val outcome = fields["outcome"]?.let(::text)
        if (outcome != null && outcome != outcomeOfState[move.third]) return "tool.moved names an outcome its state does not have"
        if ("reason" in fields && outcomeOfState[move.third] != "Rejected") return "tool.moved gives a reason for a call that was not refused"
    }
    return null
}

private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun fits(type: FieldType, value: JsonElement): Boolean {
    if (type == FieldType.Tools) return value is JsonArray && value.all { fits(FieldType.Tool, it) }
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
        FieldType.Tools -> false
        FieldType.Reason -> word() in refusalReasons
        FieldType.EndedBy -> word() in setOf("owner", "other")
        FieldType.FinishedBy -> word() in finishers
        FieldType.RunState -> word() in runStates
        FieldType.Config -> word()?.let(configText::matches) == true
        FieldType.Ending -> word() in setOf("finish", "resumable")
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
    FieldType.State -> "a state of the transition table"
    FieldType.Event -> "an event of the transition table"
    FieldType.Outcome -> "Completed, Failed, Rejected, Unknown or Cancelled"
    FieldType.ChildRun -> "the id of a child run"
    FieldType.Tool -> "a tool name"
    FieldType.ChildStep -> "the step id of a turn's tool call"
    FieldType.Tools -> "a list of tool names"
    FieldType.Reason -> "one of ${refusalReasons.joinToString()}"
    FieldType.EndedBy -> "owner or other"
    FieldType.FinishedBy -> "one of ${finishers.joinToString()}"
    FieldType.RunState -> "one of ${runStates.joinToString()}"
    FieldType.Config -> "a SHA-256 of 64 lowercase hex digits"
    FieldType.Ending -> "finish or resumable"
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
 * What the store reads at its own time [atMs] beside the events: a live run lease ([leaseLive]), a started step whose
 * approval lease has not ended ([stepLeaseLive]), a pending approval that has not expired ([awaitingDecision]) or that
 * has ([approvalExpired]), and whether the run is finished ([runFinished]), which a run finished before its store kept
 * records shows only there.
 */
internal class RecordLiveness(
    val leaseLive: Boolean,
    val stepLeaseLive: Boolean,
    val awaitingDecision: Boolean,
    val runFinished: Boolean = false,
    val approvalExpired: Boolean = false,
    val atMs: Long = 0L,
)

/** Whether the last approval asked for a step that has no record in [steps] expired before anyone decided it. */
internal fun expiredUndecided(asked: Collection<ApprovalRecord>, steps: Collection<StepRecord>): Boolean {
    val recorded = steps.map { it.step }.toSet()
    return asked.associateBy { it.binding.step }.any { (step, last) -> step !in recorded && last.state == ApprovalState.Expired }
}

/** Epoch milliseconds of the store's time, a time before 1970 read as 0. */
internal fun recordTime(epochMillis: Long): Long = maxOf(0L, epochMillis)

/**
 * The record of run [runId] as runRecord returns it: the summary first, then what the store read at its own time for it,
 * the format and table the record's head names, record id, coverage, the last sequence (`through`, -1 when empty) and the
 * events in sequence order. Throws KAIT-E228 naming the first event that does not replay.
 */
internal fun runRecordJson(
    runId: String,
    recordId: String,
    coverage: String,
    events: List<StoredRunEvent>,
    live: RecordLiveness,
    format: Long = RUN_RECORD_FORMAT,
    table: Long = RUN_RECORD_TABLE,
): JsonObject {
    val body = LinkedHashMap<String, JsonElement>()
    body["format"] = JsonPrimitive(format)
    body["table"] = JsonPrimitive(table)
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
    record["read"] = JsonObject(
        linkedMapOf(
            "atMs" to JsonPrimitive(recordTime(live.atMs)),
            "leaseLive" to JsonPrimitive(live.leaseLive),
            "stepLeaseLive" to JsonPrimitive(live.stepLeaseLive),
            "awaitingDecision" to JsonPrimitive(live.awaitingDecision),
            "approvalExpired" to JsonPrimitive(live.approvalExpired),
            "runFinished" to JsonPrimitive(live.runFinished),
        ),
    )
    record.putAll(body)
    return JsonObject(record)
}

/**
 * The hash of each configuration the run of [events] worked under, in order, an unchanged one once, and null for work under
 * one the record does not name: what is missing before a migration, work before the first `config.used`, and work of a
 * version that names none, which is told by an attempt without an id or a tool call that does not say whose step it has.
 */
internal fun configurationsUsed(coverage: String, events: List<StoredRunEvent>): List<String?> {
    val used = ArrayList<String?>()
    fun use(config: String?) {
        if (used.isEmpty() || used.last() != config) used += config
    }
    if (coverage != COVERAGE_FROM_CREATION) use(null)
    events.forEach { event ->
        val kind = text(event.payload["kind"])
        when {
            kind == CONFIG_USED -> use(text(event.payload["config"]))
            kind == "attempt.started" && "attemptId" !in event.payload -> use(null)
            kind == "tool.proposed" && "ownStep" !in event.payload -> use(null)
            kind in configuredWork && used.isEmpty() -> use(null)
        }
    }
    return used
}

/** The kinds of event of a run that worked, each after the `config.used` of the configuration it worked under. */
private val configuredWork: Set<String> =
    setOf("model.started", "tool.proposed", "approval.requested", "step.started", "step.completed", "step.failed")

/**
 * The documents of the configurations [used], by their hashes from [stored]. Throws KAIT-E228 for one that is not there or
 * is not the document its hash names.
 */
internal fun configurationDocuments(runId: String, used: List<String?>, stored: Map<String, JsonObject?>): List<JsonObject?> =
    used.map { config ->
        config?.let {
            stored[it]?.takeIf { document -> configOf(document) == it }
                ?: throw recordUnreadable(runId, "the stored document of configuration $it is missing or is not the one its hash names")
        }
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
            failure != null -> "failed" to if (FailureRules.resumeMayPass(failure) && !stepFailed) "resume" else "inspect"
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

/** An attempt recorded with an id: its [number] in its call, and whether it has no end yet. */
private class AttemptTrack(val number: Long?, var open: Boolean = true)

/** A call of a model or a tool: the attempts recorded without an id, one open at a time, and every other one [byId]. */
private class CallTrack(val target: String) {
    var attempts = 0L
    var open = false
    var ended = false
    val byId = HashMap<String, AttemptTrack>()
}

private class OpTrack(val firstStart: Long) {
    var stepped = false
    var stepOpen = false

    /** True once the operation was handed to a child run: a call to a child agent, or a step of a run scope that is a turn. */
    var linked = false
    val childWrites = HashSet<String>()

    /** Whether the step may have done something nobody recorded. What a turn writes are steps of its own run, told here. */
    val stepUncertain: Boolean get() = stepOpen && (!linked || childWrites.isNotEmpty())
}

/**
 * Checks [record] the way a reader trusts it, without running anything: format and table, sequences from 0 with no
 * gap, every event of a known kind with its fields, each traversal starting Proposed once and moving only by its table
 * from its current state, never after a terminal one, each attempt ending once after it started, and each step started at
 * most once. Attempts with an id may run side by side, and may end after their call, or have no end; those without one,
 * as format 1 has them, are numbered from 1 and open one at a time. A write call that reached its handler is uncertain
 * until it ends with an outcome other than Unknown, a call with the same idempotency key completes, or the durable step
 * it ran within ends; a repeat that failed or was refused says nothing about it. A started step is uncertain until it
 * ends, a turn step only while a write of its turn is. Returns what the summary needs, or throws KAIT-E228 naming the first event that fails.
 */
internal fun replayRunRecord(runId: String, record: JsonObject): RunRecordReplay {
    fun unreadable(what: String): Nothing = throw recordUnreadable(runId, what)
    val format = (record["format"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    val table = (record["table"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    if (format == null || format !in 1L..RUN_RECORD_FORMAT) {
        unreadable("it is in format ${record["format"]}, and this version reads formats 1 to $RUN_RECORD_FORMAT")
    }
    if (table == null || table !in 1L..RUN_RECORD_TABLE) {
        unreadable("its moves follow table ${record["table"]}, and this version reads tables 1 to $RUN_RECORD_TABLE")
    }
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
        val kind = eventKinds[kindName]?.takeIf { it.since <= format } ?: bad("is of kind $kindName, which format $format does not have")
        val fields = JsonObject(event.filterKeys { it != "seq" && it != "atMs" && it != "kind" })
        val aliasValues = fields.filterKeys { it in aliasPrefixes }
        aliasValues.entries.firstOrNull { (key, value) -> !fits(fieldTypes.getValue(key), value) }?.let { bad("has a field ${it.key} that is not an alias") }
        checkFields(kindName, kind, JsonObject(fields.filterKeys { it !in aliasPrefixes }), aliasValues.keys, format, table)?.let { bad(it) }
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
                val id = field("attemptId")
                if (track.target != field("target")) bad("starts an attempt its call cannot have now")
                if (id != null) {
                    if (track.byId.putIfAbsent(id, AttemptTrack(number("attempt"))) != null) bad("starts attempt $id again")
                } else {
                    if (track.open || track.ended) bad("starts an attempt its call cannot have now")
                    if (number("attempt") != track.attempts + 1) bad("numbers its attempt ${number("attempt")}, not ${track.attempts + 1}")
                    track.attempts++
                    track.open = true
                }
            }
            "attempt.completed", "attempt.failed" -> {
                val track = calls[field("call")] ?: bad("ends an attempt of a call that did not start")
                val id = field("attemptId")
                if (track.target != field("target")) bad("ends an attempt that is not open")
                if (id != null) {
                    val attempt = track.byId[id]?.takeIf { it.open && it.number == number("attempt") }
                        ?: bad("ends an attempt that is not open")
                    attempt.open = false
                } else {
                    if (!track.open || number("attempt") != track.attempts) bad("ends an attempt that is not open")
                    track.open = false
                }
            }
            "retry.scheduled", "retry.abandoned" -> {
                val track = calls[field("call")] ?: bad("retries a call that did not start")
                field("attemptId")?.let { if (track.byId[it]?.number != number("attempt")) bad("retries an attempt that did not start") }
            }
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
                // An approval that was given expires too, when nothing used it in time.
                val unused = format >= 2L && kindName == "approval.expired" && before == "approved"
                if (before != "requested" && !unused) bad("decides approval $approval, which is not pending")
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
            "child.linked" -> ops.getOrPut(field("op")!!) { OpTrack(seq) }.linked = true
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
            "lease.acquired", "lease.lost", "lease.released", "run.stopRequested" -> work = false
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
        .filter { (alias, op) -> if (op.stepped) op.stepUncertain else alias in openCalls || op.childWrites.isNotEmpty() }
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
