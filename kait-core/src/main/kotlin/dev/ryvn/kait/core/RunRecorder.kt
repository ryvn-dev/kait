@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Usage
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** How long a failure path waits for its event to be recorded before it gives up on it. */
internal val QUIET_BOUND: Duration = 5.seconds

/** The code a run record shows for [error]: its Kait code, TIMEOUT, CANCELLED, or OTHER, never its message. */
internal fun recordCode(error: Throwable): String = when (error) {
    is TimeoutCancellationException -> "TIMEOUT"
    is CancellationException -> "CANCELLED"
    is CutOffException -> recordCode(error.cause)
    is KaitException -> error.code.takeIf { Regex("KAIT-E[0-9]{3}").matches(it) } ?: "OTHER"
    else -> "OTHER"
}

/**
 * Records the runtime's events of stored run [runId] in its store's record with [RunRecords.appendRunEvent], once the
 * run exists ([created]) and until it is finished, under [leaseContext], the context its scope or turn was opened in,
 * so an event carries the run lease the scope holds. An event on the way to a model or a tool handler is recorded
 * before that happens, and a failure to record it, which [storeFailures] notes, stops that step; an event of a failure
 * is recorded with [appendQuietly], which never takes the failure's place and gives up after a bound under cancellation.
 * The [configuration] the work is done under is named before the first event of it; null when there is none to name.
 */
internal class RunRecorder(
    private val records: RunRecords,
    val runId: String,
    leaseContext: CoroutineContext,
    private val storeFailures: StoreFailures,
    configuration: (() -> AgentConfiguration)? = null,
    private val created: () -> Boolean,
) {
    private val leaseContext: CoroutineContext = leaseContext.minusKey(Job).minusKey(ContinuationInterceptor)

    /** Set once the run is finished: its record is sealed, and an event after it is not recorded. */
    @Volatile
    var finished: Boolean = false

    /** Whether an event is recorded now: the run exists and is not finished. */
    val enabled: Boolean get() = !finished && created()

    private val configuration: AgentConfiguration? by lazy { configuration?.invoke() }

    /** Held while the configuration is named, so that no event of the work gets into the record before it. */
    private val naming = Mutex()

    /** The one id the configuration of this start, resume or scope is recorded under, so that naming it again adds nothing. */
    private val configurationId = UUID.randomUUID().toString()

    @Volatile
    private var named = configuration == null

    init {
        opened?.invoke(records, runId)
    }

    /**
     * Records once which configuration this start, resume or scope works under, with its document, also when it is the one
     * the run had before. A failure to record it stops what would come next, as it does for every event.
     */
    suspend fun useConfiguration() {
        if (named || !enabled) return
        naming.withLock {
            if (named) return
            val used = checkNotNull(configuration)
            send(CONFIG_USED, configurationId, JsonObject(mapOf("config" to JsonPrimitive(used.hash))), mapOf("config" to used.document))
            named = true
        }
    }

    /**
     * The names of [tools] as the record of a model call shows them, a character that no tool name of Kait has as `_`; null
     * when they are the tools of the configuration, in its order.
     */
    fun offered(tools: List<ToolSpec>): List<String>? = tools.map { it.name }.takeIf { it != configuration?.tools }
        ?.map { name -> name.replace(notInToolNames, "_").take(TOOL_NAME_LENGTH).ifEmpty { "_" } }

    /** [useConfiguration] for a run that only has to finish: a record that is full takes the end of the run and goes without it. */
    suspend fun useConfigurationToFinish() {
        try {
            useConfiguration()
        } catch (e: IllegalStateException) {
            if (!refusedAsFull(e)) throw e
        }
    }

    /**
     * Records event [kind] with [fields] (nulls left out), for a call or step its private source key [op], and the
     * source keys of any other alias fields in [refs]. An event is recorded once under its [eventId], however often it
     * is appended again, as after a lost connection.
     */
    suspend fun append(
        kind: String,
        fields: List<Pair<String, Any?>>,
        op: String? = null,
        eventId: String = UUID.randomUUID().toString(),
        refs: Map<String, String> = emptyMap(),
    ) {
        if (!enabled) return
        if (kind !in workless) useConfiguration()
        val data = LinkedHashMap<String, JsonElement>()
        fields.forEach { (key, value) ->
            when (value) {
                null -> Unit
                is String -> data[key] = JsonPrimitive(value)
                is Boolean -> data[key] = JsonPrimitive(value)
                is Number -> data[key] = JsonPrimitive(value.toLong())
                is List<*> -> data[key] = JsonArray(value.map { JsonPrimitive(it as String) })
                else -> throw IllegalArgumentException("A run event field holds a number, a flag, text or a list of texts, not ${value::class}.")
            }
        }
        send(kind, eventId, JsonObject(data), (refs + listOfNotNull(op?.let { "op" to it })).mapValues { JsonPrimitive(it.value) })
    }

    private suspend fun send(kind: String, eventId: String, data: JsonObject, refs: Map<String, JsonElement>) {
        val event = JsonObject(
            mapOf("v" to JsonPrimitive(1), "kind" to JsonPrimitive(kind), "data" to data, "refs" to JsonObject(refs)),
        )
        try {
            storeFailures.noting {
                withContext(leaseContext) { recordEvent(runId, kind) { records.appendRunEvent(runId, eventId, event) } }
            }
        } catch (e: ExecutionConflictException) {
            // A finished run's record takes no event; what still runs after the finish is only read back.
            if (e.reason != ExecutionConflictReason.RunFinished) throw e
            finished = true
        }
    }

    /**
     * [append] on a failure path: it runs under cancellation, for at most [QUIET_BOUND], and a failure to record is
     * added to [primary] as suppressed, never thrown. Returns false when the event was not recorded.
     */
    suspend fun appendQuietly(
        primary: Throwable?,
        kind: String,
        fields: List<Pair<String, Any?>>,
        op: String? = null,
        eventId: String = UUID.randomUUID().toString(),
    ): Boolean = quietly(primary) { append(kind, fields, op, eventId) }

    /** Runs [appends] as [appendQuietly] does one event, all within its bound. */
    suspend fun quietly(primary: Throwable?, appends: suspend () -> Unit): Boolean {
        if (!enabled) return true
        return try {
            withContext(NonCancellable) { withTimeoutOrNull(QUIET_BOUND) { appends() } } != null
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            primary?.addSuppressed(e)
            false
        }
    }

    /**
     * The outcome that the record gives the call of [ids], which [ToolTrace.ended] recorded the end of; null when it has
     * no end, or is of a format this version cannot read. It reads the whole record.
     */
    suspend fun endOf(ids: CallIds): ToolCallOutcome? {
        if (!enabled) return null
        return eventsOf(ids)?.firstOrNull { it.text("from") == OperationState.Executing.name }?.text("outcome")?.let(ToolCallOutcome::valueOf)
    }

    /**
     * Whether the record shows the call of [ids] being handled, so that it can take the call's end; taken as so when it
     * is of a format this version cannot read. It reads the whole record.
     */
    suspend fun showsHandled(ids: CallIds): Boolean {
        if (!enabled) return false
        return eventsOf(ids)?.any { it.text("to") == OperationState.Executing.name } ?: true
    }

    /** The events of the call of [ids]; null when the record is of a format this version cannot read. */
    private suspend fun eventsOf(ids: CallIds): List<JsonObject>? {
        val record = storeFailures.noting {
            try {
                withContext(leaseContext) { records.runRecord(runId) }
            } catch (unreadable: KaitConfigurationException) {
                null
            }
        } ?: return null
        return record.getValue("events").jsonArray.map { it.jsonObject }.filter { it.text("traversal") == ids.traversal }
    }

    private fun JsonObject.text(field: String): String? = (this[field] as? JsonPrimitive)?.content

    /**
     * Records how one run of a scope or turn ended at run [version]: returned, or failed or cancelled with [failure]. A
     * turn that completed is not recorded here: the save that finishes it records that.
     */
    suspend fun exit(version: Long, failure: Throwable?) {
        when (failure) {
            null -> appendQuietly(null, "run.returned", listOf("version" to version))
            is CancellationException ->
                appendQuietly(failure, "run.cancelled", listOf("version" to version, "code" to recordCode(failure)))
            else -> appendQuietly(failure, "run.failed", listOf("version" to version, "code" to recordCode(failure)))
        }
    }

    /** Records that the result of step [step] was read back from the store for a call, with [outcome]. */
    suspend fun replayed(step: StepKey, outcome: ToolCallOutcome) {
        append("tool.replayed", listOf("call" to UUID.randomUUID().toString(), "outcome" to outcome.name), stepSource(step))
    }

    /** Records that the block of step [step] threw [error], and whether a store call did, before its failure is stored. */
    suspend fun stepThrew(step: StepKey, error: Throwable) {
        appendQuietly(error, "error.raised", listOf("code" to recordCode(error), "store" to storeFailures.caused(error)), stepSource(step))
    }

    companion object {
        private val notInToolNames = Regex("[^a-zA-Z0-9_-]")
        private const val TOOL_NAME_LENGTH = 64

        /**
         * The events that name no configuration, because nothing was done under it: a stored result read back, and how a
         * call ended. So a run of an earlier version that a scope only reads back stays readable to that version.
         */
        private val workless = setOf("tool.replayed", "run.returned", "run.failed", "run.cancelled", "error.raised")

        /** Test seam: told of each recorder opened, so that the tests read back every record the runtime writes. */
        @JvmField
        @Volatile
        var opened: ((RunRecords, String) -> Unit)? = null
    }
}

/**
 * The private source key of the idempotency key [key] that a call of tool [tool] made with its key function: two calls
 * with the same one are the same write.
 */
internal fun keySource(tool: String, key: String): String = "key:" + canonicalArgumentsHash(
    JsonObject(mapOf("tool" to JsonPrimitive(tool), "key" to JsonPrimitive(key))),
)

/** True when a store refused an event with [failure] because the run's record is full, as [recordFull] says. */
private fun refusedAsFull(failure: Throwable): Boolean = failure is IllegalStateException && failure !is CancellationException

/** The ids a tool call has in its run's record: the [call], and its [traversal] of the transition table. */
internal class CallIds(val call: String = UUID.randomUUID().toString(), val traversal: String = UUID.randomUUID().toString()) {
    /** Set once this process recorded the call's proposal; not known of a call read back from a checkpoint. */
    @Volatile
    var proposed: Boolean = false

    /** The id of this call's one event of [kind], the same whenever a resume records it again. */
    fun eventId(kind: String): String = UUID.nameUUIDFromBytes("$traversal:$kind".toByteArray()).toString()
}

/** One run of a tool's handler as the record names it: its [number] in its call, an [id] of its own, and when it began. */
internal class ToolAttempt(val number: Int, val id: String) {
    val began: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()
}

/**
 * The events of one managed tool call under [op], the private source key of its step or operation: its proposal,
 * each move of its [ToolOperation] after the move was made, and its attempts. Once an event of the call was not
 * recorded, none of its later events is, so the record never shows a move from a state it did not reach; a call made
 * before its run exists is left out whole, though the run is created while the call runs. A call made in the block of a
 * durable step names that step, [within], and one a model made its [position]. A call that has its own step ([ownStep])
 * records an end that is known though it is cancelled meanwhile. A full record takes the end of a step but no other
 * event, so an end it refuses is left out when a step still records it.
 */
internal class ToolTrace(
    private val recorder: RunRecorder,
    private val op: String,
    private val write: Boolean,
    private val ids: CallIds = CallIds(),
    private val within: StepKey? = null,
    private val ownStep: Boolean = false,
    private val position: CallPosition? = null,
) {
    private val call get() = ids.call

    /** The id the record shows the call under; null when the record does not show it. */
    val recordedCall: String? get() = ids.call.takeIf { ids.proposed }

    /** What refused the call before its handler, in a word of the record; set before the move that ends it, null when none fits. */
    @Volatile
    var refusal: String? = null
    private val traversal get() = ids.traversal

    private val recordedByStep get() = ownStep || within != null

    /** Whether the record alone keeps how the call ended, because no step does. */
    val keepsEnd: Boolean get() = !recordedByStep

    @Volatile
    private var broken = false

    /** What kept the end of the call's attempt from the record; the call goes on with it until its step holds its end. */
    @Volatile
    private var lostAttempt: Throwable? = null

    /** The [keySource] of the call's idempotency key, set before its handler is called when its tool's key function made one. */
    @Volatile
    var key: String? = null

    /** Leaves the rest of the call to be recorded elsewhere, by [ended]: this trace records nothing more of it. */
    fun handOver() {
        broken = true
    }

    /**
     * Records the end of a call handed over while Executing, with [outcome]; once, however often a resume repeats it.
     * [substituted] says that a middleware gave it on a resume, without what the call was handed to. A
     * record that is full goes without it, so the turn can still end; so does one that does not show the call, whose
     * delegation began over a store object that keeps no records.
     */
    suspend fun ended(outcome: ToolCallOutcome, substituted: Boolean) {
        if (!ids.proposed && !recorder.showsHandled(ids)) return
        val event = if (substituted) OperationEvent.AnsweredWithoutHandler else endedWith(outcome)
        val move = OperationMove(OperationState.Executing, event, transition(OperationState.Executing, event))
        try {
            recorder.append("tool.moved", listOf("call" to call) + moveFields(move), op, ids.eventId("tool.moved"))
            if (substituted) {
                recorder.append("tool.substituted", listOf("call" to call, "outcome" to outcome.name), op, ids.eventId("tool.substituted"))
            }
        } catch (e: IllegalStateException) {
            if (!refusedAsFull(e)) throw e
        }
    }

    // Only the tool.* events name the operation; attempts and retries name the call alone.
    private fun opOf(kind: String): String? = op.takeIf { kind.startsWith("tool.") }

    private suspend fun append(
        kind: String,
        vararg fields: Pair<String, Any?>,
        refs: Map<String, String> = emptyMap(),
        ended: Boolean = false,
    ) {
        if (broken) return
        val eventId = UUID.randomUUID().toString()
        val send: suspend () -> Unit = { recorder.append(kind, listOf("call" to call) + fields, opOf(kind), eventId, refs) }
        try {
            if (ended && ownStep) recordKnownEnd(send) else send()
        } catch (e: Throwable) {
            broken = true
            if (!ended || !recordedByStep || !refusedAsFull(e)) throw e
        }
    }

    private suspend fun appendQuietly(primary: Throwable?, kind: String, vararg fields: Pair<String, Any?>) {
        if (broken) return
        if (!recorder.appendQuietly(primary, kind, listOf("call" to call) + fields, opOf(kind))) broken = true
    }

    suspend fun proposed() {
        if (!recorder.enabled) {
            broken = true
            return
        }
        append(
            "tool.proposed", "traversal" to traversal, "write" to write, "ownStep" to ownStep, "step" to position?.step,
            "index" to position?.index,
            refs = within?.let { mapOf("within" to stepSource(it)) } ?: emptyMap(),
        )
        ids.proposed = true
    }

    /** Records a call refused before it had a tool: proposed, then moved to Denied. */
    suspend fun refused() {
        proposed()
        append(
            "tool.moved", "traversal" to traversal, "from" to OperationState.Proposed.name, "event" to OperationEvent.Refused.name,
            "to" to OperationState.Denied.name, "outcome" to ToolCallOutcome.Rejected.name, "reason" to refusal,
        )
    }

    private fun moveFields(move: OperationMove): Array<Pair<String, Any?>> = arrayOf(
        "traversal" to traversal, "from" to move.from.name, "event" to move.event.name, "to" to move.to.name,
        "outcome" to outcomeOf(move.to)?.name, "reason" to reasonOf(move),
    )

    /** Why [move] refused the call before its handler; null for any other move, a refusal read back from the call's step included. */
    private fun reasonOf(move: OperationMove): String? = when {
        outcomeOf(move.to) != ToolCallOutcome.Rejected || move.from == OperationState.Executing -> null
        move.event == OperationEvent.ReplayedRejected -> null
        move.from == OperationState.AwaitingApproval || move.event == OperationEvent.ApprovalExpired -> "approval"
        else -> refusal
    }

    private fun moveRefs(move: OperationMove): Map<String, String> =
        key?.takeIf { move.to == OperationState.Executing }?.let { mapOf("key" to it) } ?: emptyMap()

    /** Records the moves [operation] made since the last call, in order; throws what kept its attempt's end from the record. */
    suspend fun moved(operation: ToolOperation) {
        for (move in operation.takeMoves()) {
            if (move.from == OperationState.Executing) lostAttempt?.let { throw it }
            append("tool.moved", *moveFields(move), refs = moveRefs(move), ended = move.from == OperationState.Executing)
        }
    }

    /** [moved] on the way of failure [primary], which holds why a move was not recorded; false when one of them was not. */
    suspend fun movedQuietly(operation: ToolOperation, primary: Throwable): Boolean {
        lostAttempt?.let { if (it !== primary) primary.addSuppressed(it) }
        if (broken) return true
        for (move in operation.takeMoves()) appendQuietly(primary, "tool.moved", *moveFields(move))
        return !broken
    }

    /** Records that a `wrapToolCall` middleware answered the call with [outcome] without its handler. */
    suspend fun substituted(outcome: ToolCallOutcome) = append("tool.substituted", "outcome" to outcome.name)

    /** Records the start of attempt [number] of the tool, before it runs. */
    suspend fun attemptStarted(number: Int): ToolAttempt {
        val id = UUID.randomUUID().toString()
        append("attempt.started", "attempt" to number, "attemptId" to id, "target" to "tool")
        return ToolAttempt(number, id)
    }

    /**
     * Records that [attempt] returned. When the record does not take it, a call with a step of its own goes on, so
     * that its step still holds how it ended, and stops at [moved].
     */
    suspend fun attemptCompleted(attempt: ToolAttempt) {
        try {
            append(
                "attempt.completed", "attempt" to attempt.number, "attemptId" to attempt.id, "target" to "tool",
                "durationMs" to attempt.began.elapsedNow().inWholeMilliseconds, ended = true,
            )
        } catch (e: Throwable) {
            if (!ownStep || isFatal(e)) throw e
            lostAttempt = e
        }
    }

    suspend fun attemptFailed(attempt: ToolAttempt, error: Throwable) = appendQuietly(
        error, "attempt.failed", "attempt" to attempt.number, "attemptId" to attempt.id, "target" to "tool",
        "durationMs" to attempt.began.elapsedNow().inWholeMilliseconds, "code" to recordCode(error),
    )

    suspend fun retryScheduled(attempt: ToolAttempt, wait: Duration, error: Throwable) = append(
        "retry.scheduled", "attempt" to attempt.number, "attemptId" to attempt.id, "delayMs" to wait.inWholeMilliseconds,
        "source" to "policy", "code" to recordCode(error),
    )

    suspend fun retryAbandoned(attempt: ToolAttempt, error: Throwable) =
        appendQuietly(error, "retry.abandoned", "attempt" to attempt.number, "attemptId" to attempt.id)
}

/**
 * The [ModelTrace] of the model call running in this coroutine, for [RetryMiddleware]; null for a call of a run that
 * keeps no record, so a call nested in another never records into the outer one.
 */
internal class ModelCallTrace(val trace: ModelTrace?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ModelCallTrace>
}

/**
 * The events of one logical model call of model step [step]: its start, each provider attempt, the retries
 * [RetryMiddleware] schedules, and its end. A call made before its run exists is left out whole, and once the store refused
 * an event of the call, none of its later events is recorded.
 *
 * Attempts are recorded as they happen, each under an id of its own, so that a middleware may ask the provider twice at
 * once, and one it leaves behind is recorded after its call ended, or shows no end. An attempt cancelled while its start is
 * recorded was not sent, and shows no end either.
 */
internal class ModelTrace(private val recorder: RunRecorder, request: ModelRequest) {
    /** One provider attempt: its [number] in the order the attempts of the call began. */
    private class Attempt(val number: Int) {
        val id: String = UUID.randomUUID().toString()
    }

    private val call = UUID.randomUUID().toString()
    private val step = request.step

    /** The request as the last layer of the call passed it on: what the call shows when no provider is asked. */
    @Volatile
    var passedOn: ModelRequest = request

    /** Held while the start of the call or of an attempt is recorded, so that the record has them in their order. */
    private val starting = Mutex()

    /** The call's start as it is recorded, under one id: decided once, by the first request that gets to the provider. */
    private var start: List<Pair<String, Any?>>? = null
    private val startId = UUID.randomUUID().toString()

    /** True once the record shows the call's start. */
    var begun = false
        private set

    /** Why the start was not recorded: no provider is asked by this call then, whatever a middleware makes of it. */
    private var notBegun: Throwable? = null

    @Volatile
    private var last: Attempt? = null
    private val failed = Collections.synchronizedMap(IdentityHashMap<Throwable, Attempt>())

    /**
     * Set when the record does not show the call, because its run did not exist when it began, or when its store refused
     * an event: none after it is recorded.
     */
    @Volatile
    private var broken = !recorder.enabled

    /** Records an event of the call; one that is [known] to have happened also when a cancellation cuts that off. */
    private suspend fun append(
        kind: String,
        fields: List<Pair<String, Any?>>,
        known: Boolean = false,
        eventId: String = UUID.randomUUID().toString(),
    ) {
        if (broken) return
        val send: suspend () -> Unit = { recorder.append(kind, listOf("call" to call) + fields, eventId = eventId) }
        try {
            if (known) recordKnownEnd(send) else send()
        } catch (e: Throwable) {
            // A cancellation takes nothing from what the other attempts of the call record.
            if (e !is CancellationException) broken = true
            throw e
        }
    }

    private suspend fun appendQuietly(primary: Throwable, kind: String, fields: List<Pair<String, Any?>>) {
        if (!broken && !recorder.quietly(primary) { append(kind, fields) }) broken = true
    }

    private fun Attempt.fields(vararg more: Pair<String, Any?>): List<Pair<String, Any?>> =
        listOf("attempt" to number, "attemptId" to id) + more

    /** Records once that the call began, with the tools [request] offers when they are not the configuration's. */
    suspend fun started(request: ModelRequest = passedOn): Unit = starting.withLock {
        notBegun?.let { throw it }
        if (begun || broken) return
        val fields = start ?: listOf("step" to step, "offered" to recorder.offered(request.tools)).also { start = it }
        try {
            append("model.started", fields, eventId = startId)
        } catch (e: Throwable) {
            if (e !is CancellationException) notBegun = e
            throw e
        }
        begun = true
    }

    /** Runs one provider attempt, [send], recording its start before it and its end after it. */
    suspend fun <T> attempt(send: suspend () -> T): T {
        val attempt = starting.withLock {
            Attempt((last?.number ?: 0) + 1).also {
                last = it
                append("attempt.started", it.fields("target" to "model"))
            }
        }
        val began = TimeSource.Monotonic.markNow()
        val response = try {
            send()
        } catch (e: Throwable) {
            failed[e] = attempt
            val status = (e as? ProviderException)?.statusCode?.takeIf { it in 100..599 }
            appendQuietly(
                e, "attempt.failed",
                attempt.fields(
                    "target" to "model", "durationMs" to began.elapsedNow().inWholeMilliseconds, "code" to recordCode(e), "status" to status,
                ),
            )
            throw e
        }
        append(
            "attempt.completed", attempt.fields("target" to "model", "durationMs" to began.elapsedNow().inWholeMilliseconds), known = true,
        )
        return response
    }

    /** The attempt that failed with [error], or the last one that began when none did; null when the call made none. */
    private fun attemptOf(error: Throwable): Attempt? =
        generateSequence(error) { it.cause }.take(CAUSES).firstNotNullOfOrNull { failed[it] } ?: last

    /** Records that the retry middleware waits [wait] after an attempt failed with [error]; [source] says why that long. */
    suspend fun retryScheduled(wait: Duration, source: String, error: Throwable) {
        val attempt = attemptOf(error) ?: return
        append("retry.scheduled", attempt.fields("delayMs" to wait.inWholeMilliseconds, "source" to source, "code" to recordCode(error)))
    }

    suspend fun retryAbandoned(error: Throwable) {
        val attempt = attemptOf(error) ?: return
        appendQuietly(error, "retry.abandoned", attempt.fields())
    }

    /** Records the call's end with the [usage] and the number of [toolCalls] of its reply. */
    suspend fun completed(usage: Usage?, toolCalls: Int) {
        started()
        append(
            "model.completed",
            listOf("step" to step, "inputTokens" to usage?.inputTokens, "outputTokens" to usage?.outputTokens, "toolCalls" to toolCalls),
        )
    }

    suspend fun failed(error: Throwable) {
        if (!broken && !recorder.quietly(error) { started() }) broken = true
        appendQuietly(error, "model.failed", listOf("step" to step, "code" to recordCode(error)))
    }

    private companion object {
        /** How many causes of a failure are looked through for the attempt that threw it. */
        const val CAUSES = 16
    }
}
