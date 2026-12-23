@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
 */
internal class RunRecorder(
    private val records: RunRecords,
    val runId: String,
    leaseContext: CoroutineContext,
    private val storeFailures: StoreFailures,
    private val created: () -> Boolean,
) {
    private val leaseContext: CoroutineContext = leaseContext.minusKey(Job).minusKey(ContinuationInterceptor)

    /** Set once the run is finished: its record is sealed, and an event after it is not recorded. */
    @Volatile
    var finished: Boolean = false

    /** Whether an event is recorded now: the run exists and is not finished. */
    val enabled: Boolean get() = !finished && created()

    init {
        opened?.invoke(records, runId)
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
        val data = LinkedHashMap<String, JsonElement>()
        fields.forEach { (key, value) ->
            when (value) {
                null -> Unit
                is String -> data[key] = JsonPrimitive(value)
                is Boolean -> data[key] = JsonPrimitive(value)
                is Number -> data[key] = JsonPrimitive(value.toLong())
                else -> throw IllegalArgumentException("A run event field holds a number, a flag or text, not ${value::class}.")
            }
        }
        val event = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "kind" to JsonPrimitive(kind),
                "data" to JsonObject(data),
                "refs" to JsonObject((refs + listOfNotNull(op?.let { "op" to it })).mapValues { JsonPrimitive(it.value) }),
            ),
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

    /** Records that the block of step [step] threw [error], before its failure is stored. */
    suspend fun stepThrew(step: StepKey, error: Throwable) {
        appendQuietly(error, "error.raised", listOf("code" to recordCode(error)), stepSource(step))
    }

    companion object {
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

/**
 * The events of one managed tool call under [op], the private source key of its step or operation: its proposal,
 * each move of its [ToolOperation] after the move was made, and its attempts. Once an event of the call was not
 * recorded, none of its later events is, so the record never shows a move from a state it did not reach; a call made
 * before its run exists is left out whole, though the run is created while the call runs. A call made in
 * the block of a durable step names that step, [within]. A call that has its own step ([ownStep]) records an end that
 * is known though it is cancelled meanwhile. A full record takes the end of a step but no other event, so an end it
 * refuses is left out when a step still records it.
 */
internal class ToolTrace(
    private val recorder: RunRecorder,
    private val op: String,
    private val write: Boolean,
    private val ids: CallIds = CallIds(),
    private val within: StepKey? = null,
    private val ownStep: Boolean = false,
) {
    private val call get() = ids.call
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
     * Records the end of a call handed over while Executing, with [outcome]; once, however often a resume repeats it. A
     * record that is full goes without it, so the turn can still end; so does one that does not show the call, whose
     * delegation began over a store object that keeps no records.
     */
    suspend fun ended(outcome: ToolCallOutcome) {
        if (!ids.proposed && !recorder.showsHandled(ids)) return
        val event = endedWith(outcome)
        val move = OperationMove(OperationState.Executing, event, transition(OperationState.Executing, event))
        try {
            recorder.append("tool.moved", listOf("call" to call) + moveFields(move), op, ids.eventId("tool.moved"))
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
            "tool.proposed", "traversal" to traversal, "write" to write,
            refs = within?.let { mapOf("within" to stepSource(it)) } ?: emptyMap(),
        )
        ids.proposed = true
    }

    /** Records a call refused before it had a tool: proposed, then moved to Denied. */
    suspend fun refused() {
        proposed()
        append(
            "tool.moved", "traversal" to traversal, "from" to OperationState.Proposed.name, "event" to OperationEvent.Refused.name,
            "to" to OperationState.Denied.name, "outcome" to ToolCallOutcome.Rejected.name,
        )
    }

    private fun moveFields(move: OperationMove): Array<Pair<String, Any?>> = arrayOf(
        "traversal" to traversal, "from" to move.from.name, "event" to move.event.name, "to" to move.to.name,
        "outcome" to outcomeOf(move.to)?.name,
    )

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

    /** Records the start of attempt [attempt] of the tool, before it runs, and returns its start time. */
    suspend fun attemptStarted(attempt: Int): TimeSource.Monotonic.ValueTimeMark {
        append("attempt.started", "attempt" to attempt, "target" to "tool")
        return TimeSource.Monotonic.markNow()
    }

    /**
     * Records that attempt [attempt] returned. When the record does not take it, a call with a step of its own goes on, so
     * that its step still holds how it ended, and stops at [moved].
     */
    suspend fun attemptCompleted(attempt: Int, started: TimeSource.Monotonic.ValueTimeMark) {
        try {
            append(
                "attempt.completed", "attempt" to attempt, "target" to "tool",
                "durationMs" to started.elapsedNow().inWholeMilliseconds, ended = true,
            )
        } catch (e: Throwable) {
            if (!ownStep || isFatal(e)) throw e
            lostAttempt = e
        }
    }

    suspend fun attemptFailed(attempt: Int, started: TimeSource.Monotonic.ValueTimeMark, error: Throwable) = appendQuietly(
        error, "attempt.failed", "attempt" to attempt, "target" to "tool",
        "durationMs" to started.elapsedNow().inWholeMilliseconds, "code" to recordCode(error),
    )

    suspend fun retryScheduled(attempt: Int, wait: Duration, error: Throwable) = append(
        "retry.scheduled", "attempt" to attempt, "delayMs" to wait.inWholeMilliseconds, "source" to "policy",
        "code" to recordCode(error),
    )

    suspend fun retryAbandoned(attempt: Int, error: Throwable) = appendQuietly(error, "retry.abandoned", "attempt" to attempt)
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
 * [RetryMiddleware] schedules, and its end. Once an event of the call was not recorded, none of its later events is, and
 * a call made before its run exists is left out whole.
 *
 * A record has one attempt of a call open at a time. An attempt that began beside another, as when a middleware calls
 * its handler twice at once, is recorded whole once both have ended, and not at all when the call ended before that.
 */
internal class ModelTrace(private val recorder: RunRecorder, private val step: Int) {
    /** One provider attempt: its [number] in the record, 0 until its start is recorded, and the events that wait for that. */
    private class Attempt {
        var number = 0
        val waiting = mutableListOf<Pair<String, List<Pair<String, Any?>>>>()
    }

    private val call = UUID.randomUUID().toString()

    /** Held while events of the call are recorded; guards the fields below. */
    private val order = Mutex()
    private var attempts = 0
    private var open = false
    private var ended = false
    private val beside = mutableListOf<Attempt>()
    private val failed = IdentityHashMap<Throwable, Attempt>()

    /** Set when an event of the call was not recorded, or it is not known whether it was: none after it is. */
    @Volatile
    private var broken = false

    /** Records an event of the call; one that is [known] to have happened also when a cancellation cuts that off. */
    private suspend fun append(kind: String, fields: List<Pair<String, Any?>>, known: Boolean = false) {
        val eventId = UUID.randomUUID().toString()
        val send: suspend () -> Unit = { recorder.append(kind, listOf("call" to call) + fields, eventId = eventId) }
        if (known) recordKnownEnd(send) else send()
    }

    private suspend fun recording(events: suspend () -> Unit) = order.withLock {
        if (broken) return@withLock
        try {
            events()
        } catch (e: Throwable) {
            broken = true
            throw e
        }
    }

    private suspend fun recordingQuietly(primary: Throwable, events: suspend () -> Unit) {
        if (!broken && !recorder.quietly(primary) { recording(events) }) broken = true
    }

    suspend fun started() {
        if (recorder.enabled) recording { append("model.started", listOf("step" to step)) } else broken = true
    }

    /** Runs one provider attempt, [send], recording its start before it, unless another is open, and its end after it. */
    suspend fun <T> attempt(send: suspend () -> T): T {
        val attempt = Attempt()
        recording { if (!open && !ended) start(attempt) }
        val started = TimeSource.Monotonic.markNow()
        val response = try {
            send()
        } catch (e: Throwable) {
            val took = started.elapsedNow().inWholeMilliseconds
            val status = (e as? ProviderException)?.statusCode?.takeIf { it in 100..599 }
            recordingQuietly(e) {
                failed[e] = attempt
                end(attempt, "attempt.failed", listOf("durationMs" to took, "code" to recordCode(e), "status" to status))
            }
            throw e
        }
        val took = started.elapsedNow().inWholeMilliseconds
        recording { end(attempt, "attempt.completed", listOf("durationMs" to took), known = true) }
        return response
    }

    private suspend fun start(attempt: Attempt, known: Boolean = false) {
        append("attempt.started", listOf("attempt" to attempts + 1, "target" to "model"), known)
        attempt.number = ++attempts
        open = true
    }

    /** Records the end of [attempt], and then the attempts that ended beside it. */
    private suspend fun end(attempt: Attempt, kind: String, fields: List<Pair<String, Any?>>, known: Boolean = false) {
        val beganBeside = attempt.number == 0
        if (beganBeside) beside += attempt
        record(attempt, kind, listOf("target" to "model") + fields, known)
        if (!beganBeside) open = false
        while (!open && !ended && beside.isNotEmpty()) {
            val next = beside.removeFirst()
            start(next, known)
            next.waiting.forEach { (event, its) -> record(next, event, its, known) }
            open = false
        }
    }

    /** Records [kind] of [attempt], or keeps it until the attempt's start is recorded. */
    private suspend fun record(attempt: Attempt, kind: String, fields: List<Pair<String, Any?>>, known: Boolean = false) {
        if (attempt.number == 0) attempt.waiting += kind to fields else append(kind, listOf("attempt" to attempt.number) + fields, known)
    }

    /** Records [kind], what the retry middleware does about an attempt that failed with [error]. */
    private suspend fun retry(kind: String, error: Throwable, vararg fields: Pair<String, Any?>) {
        val attempt = generateSequence(error) { it.cause }.take(CAUSES).firstNotNullOfOrNull { failed[it] }
        record(attempt ?: Attempt().apply { number = attempts }, kind, fields.toList())
    }

    /** Records that the retry middleware waits [wait] after an attempt failed with [error]; [source] says why that long. */
    suspend fun retryScheduled(wait: Duration, source: String, error: Throwable) = recording {
        retry("retry.scheduled", error, "delayMs" to wait.inWholeMilliseconds, "source" to source, "code" to recordCode(error))
    }

    suspend fun retryAbandoned(error: Throwable) = recordingQuietly(error) { retry("retry.abandoned", error) }

    suspend fun completed(usage: Usage?) = recording {
        ended = true
        append("model.completed", listOf("step" to step, "inputTokens" to usage?.inputTokens, "outputTokens" to usage?.outputTokens))
    }

    suspend fun failed(error: Throwable) = recordingQuietly(error) {
        ended = true
        append("model.failed", listOf("step" to step, "code" to recordCode(error)))
    }

    private companion object {
        /** How many causes of a failure are looked through for the attempt that threw it. */
        const val CAUSES = 16
    }
}
