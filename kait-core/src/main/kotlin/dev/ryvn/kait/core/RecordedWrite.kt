package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Experimental: makes one write and records it, without an agent or a model. A call that finds the write done returns its
 * stored answer; one that cannot say whether it happened returns [WriteOutcome.Unknown] and does not make it again.
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 *
 * ```
 * val outcome = store.recordedWrite("refund-42", "refund", boundTo = "42: 1900 cents", find = { key -> payments.find(key) }) { key ->
 *     payments.refund(order = "42", cents = 1900, idempotencyKey = key)
 * }
 * ```
 *
 * [runId] is the id of the business operation, and the run holds this one write: a second write of the same operation gets a
 * run id of its own. Do not take the id of a request, of a tool call or of an invocation, which is new each time: the same
 * write would then be made again. [id] names the work in the store and in logs. [boundTo] is what the write is about, such as
 * the order and the amount. A call with ids that were used with other content, or for other work, is
 * [WriteOutcome.NotDone], its reason names the earlier work, and [block] does not run.
 *
 * [block] makes the write and gets the idempotency key to send with it, which is the same in every process. What it does
 * decides the outcome:
 * - it returns: the value is recorded, the run is finished, and this and every later call is [WriteOutcome.Done];
 * - it throws `ToolException`, which says that nothing took effect: [WriteOutcome.NotDone]. A later call tries again, as the
 *   next version of the step and so under a new key;
 * - it throws anything else, does not answer within [timeout], or its process stops: nobody knows yet. [find] is asked, in
 *   this call where there still is one and else in the next one.
 *
 * [find] asks the other system for the write with that key and returns its answer, or null when it knows none. A found answer
 * is recorded and makes the write [WriteOutcome.Done]. Null leaves it [WriteOutcome.Unknown], because the request can still be
 * on its way, and so does a [find] that fails or none at all: [WriteOutcome.Unknown.why] says which. A person or a job then
 * settles it with [reconcileCompleted], or with [reconcileFailed], after which a later call writes again.
 *
 * [timeout] bounds [block], and [find] once more. A cancelled call throws its cancellation, a store that fails before the write
 * began throws its error, and a call in the block of a read step throws KAIT-E146; every other end is a value. On a store with
 * run leases a call while another one is at work is [WriteOutcome.Unknown] with [UnknownWhy.StillRunning]. Keep finished runs as
 * long as the same request can come again (`deleteFinishedRuns`): once a run is gone, its write is made again.
 */
@ExperimentalKaitApi
public suspend inline fun <reified T> ExecutionStore.recordedWrite(
    runId: String,
    id: String,
    boundTo: String,
    timeout: Duration = 2.minutes,
    noinline find: (suspend (key: String) -> T?)? = null,
    noinline block: suspend (key: String) -> T,
): WriteOutcome<T> = recordedWrite(runId, id, boundTo, serializer<T>(), timeout, find, block)

/**
 * Experimental: [recordedWrite] whose answer is recorded with [serializer]. A call that cannot say whether the write happened
 * returns [WriteOutcome.Unknown] and does not make it again.
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 */
@ExperimentalKaitApi
public suspend fun <T> ExecutionStore.recordedWrite(
    runId: String,
    id: String,
    boundTo: String,
    serializer: KSerializer<T>,
    timeout: Duration = 2.minutes,
    find: (suspend (key: String) -> T?)? = null,
    block: suspend (key: String) -> T,
): WriteOutcome<T> {
    require(runId.isNotBlank()) {
        "recordedWrite got a blank runId. Pass the id of the business operation, such as \"refund-42\": a repeated request " +
            "must bring the same id, so that the write is found and not made again."
    }
    require(id.isNotBlank()) { "recordedWrite got a blank id. Name the work, such as \"refund\"; the name stands in the store and in logs." }
    requirePositive(timeout, "recordedWrite")
    return RecordedWriteCall(this, runId, id, JsonPrimitive(boundTo), serializer, timeout, find, block).run()
}

/** The sentences a model may read as the result of a recorded write that is not done. They hold no key, id or code. */
private object ForTheModel {
    const val UNKNOWN = "It is not known whether this was done."
    const val OTHER_WORK = "This was not done. An earlier request with the same id was for something else."
    const val NOT_DONE = "This was not done."

    /** With [said], the message of a `ToolException`, which a model reads from a tool too. */
    fun notDone(said: String): String = "This was not done: $said"
}

/** The code that the message of each exception of Kait begins with. */
private val codeInFront = Regex("^KAIT-E[0-9]{3}: ")

/** One call of [recordedWrite]. Each version of step [id] is one try; only a try that says nothing took effect is followed by another. */
@OptIn(ExperimentalKaitApi::class)
private class RecordedWriteCall<T>(
    private val store: ExecutionStore,
    private val runId: String,
    private val id: String,
    private val boundTo: JsonPrimitive,
    private val serializer: KSerializer<T>,
    private val timeout: Duration,
    private val find: (suspend (key: String) -> T?)?,
    private val block: suspend (key: String) -> T,
) {
    private val bound = boundToHash(boundTo)

    /** The step whose block this call entered: from then on the call ends in an outcome, unless it is cancelled. */
    @Volatile
    private var entered: StepKey? = null

    suspend fun run(): WriteOutcome<T> {
        refuseInReadStep("Recorded write '$id'")
        if (generateSequence(currentCoroutineContext()[OpenScope]) { it.around }.any { it.runId == runId && it.store === store }) {
            return refused(
                "Run '$runId' is open as a run scope around this call, and the run of a recorded write holds that write alone. Make " +
                    "the write with durableStep of that scope, or give it a run id of its own, such as \"$runId-$id\".",
            )
        }
        // What this write came to is noted around it when that is known, not when its first try ends.
        val around = currentCoroutineContext()[EffectWatch]
        val outcome = try {
            withContext(EffectWatch(runId, null)) { outcome() }
        } catch (e: Throwable) {
            entered?.let { around?.noteUnknown(UnknownEffect("Recorded write", id, stepIntentId(runId, it))) }
            throw e
        }
        when (outcome) {
            is WriteOutcome.Done -> around?.noteLandedWrite(id, stepIntentId(runId, entered ?: StepKey(id, 1)), declared = true)
            is WriteOutcome.Unknown -> around?.noteUnknown(UnknownEffect("Recorded write", id, outcome.key))
            is WriteOutcome.NotDone -> Unit
        }
        return outcome
    }

    private suspend fun outcome(): WriteOutcome<T> =
        try {
            store.underRunLease(runId) { checkNotNull(settled(mayStart = true)) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            afterFailure(e)
        }

    /**
     * What the write came to when the call failed with [failure], as when it lost its lease or another worker was faster. The
     * run is read once more, and nothing starts.
     */
    private suspend fun afterFailure(failure: Exception): WriteOutcome<T> {
        if (failure.isHeldByAnother) return stillRunning(failure as ExecutionConflictException)
        if (entered == null && failure !is ExecutionConflictException) throw failure
        return try {
            store.underRunLease(runId) { settled(mayStart = false) }
        } catch (again: Exception) {
            currentCoroutineContext().ensureActive()
            if (again.isHeldByAnother) return stillRunning(again as ExecutionConflictException)
            val step = entered ?: throw failure
            val why = if (find == null) UnknownWhy.NoCheck else checkFailed("The other system was not asked, because the store failed", again)
            unknown(step, why, null)
        } ?: throw failure
    }

    private val Exception.isHeldByAnother: Boolean
        get() = this is ExecutionConflictException && reason == ExecutionConflictReason.StepRunning

    /**
     * What the stored run says of the write, after a first try when it [mayStart] one and none is open; null when there is
     * nothing to say without one. The caller holds the run's lease when it has one.
     */
    private suspend fun settled(mayStart: Boolean): WriteOutcome<T>? {
        val stored = store.loadRun(runId) ?: return if (mayStart) firstTry(StepKey(id, 1)) else null
        otherWork(stored)?.let { return refused(it) }
        return when (val last = stored.steps.maxByOrNull { it.step.version }) {
            is StepRecord.Completed -> done(last, stored)
            is StepRecord.Started -> asked(last)
            is StepRecord.Failed -> if (mayStart) nextTry(last, stored) else notDone(last)
            null -> if (mayStart) firstTry(StepKey(id, 1)) else null
        }
    }

    private suspend fun nextTry(last: StepRecord.Failed, stored: StoredRun): WriteOutcome<T> =
        if (stored.run.status == RunStatus.Finished) {
            notDone(last, " Run '$runId' is finished, so it is not tried again under this id.")
        } else {
            firstTry(StepKey(id, last.step.version + 1))
        }

    private suspend fun firstTry(step: StepKey): WriteOutcome<T> {
        val value = try {
            store.stepsOnly(runId, timeout) { state ->
                state.durableStep(step, boundTo, serializer, ToolRetryPolicy.Never) {
                    entered = step
                    block(stepIntentId(runId, step))
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (entered == null) throw e
            return checkNotNull(settled(mayStart = false)) { "Run '$runId' holds no record of step '${step.id}', which it took." }
        }
        finish()
        return WriteOutcome.Done(value, repeated = false)
    }

    private suspend fun done(record: StepRecord.Completed, stored: StoredRun): WriteOutcome<T> {
        val value = recordedResult(runId, record.step, record.result, serializer)
        if (stored.run.status != RunStatus.Finished) finish()
        return WriteOutcome.Done(value, repeated = entered == null)
    }

    /** What the other system says of the write that [record] left open, recorded when it knows it. */
    private suspend fun asked(record: StepRecord.Started): WriteOutcome<T> {
        val step = record.step
        if (DurableRunState(store, runId).inFlight(step)) return unknown(step, UnknownWhy.StillRunning, record.startedAt)
        val find = find ?: return unknown(step, UnknownWhy.NoCheck, record.startedAt)
        val answer = try {
            withTimeoutOrNull(timeout) { Answer(find(stepIntentId(runId, step))) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return unknown(step, checkFailed("The question to the other system failed", e), record.startedAt)
        } ?: return unknown(step, UnknownWhy.CheckFailed("The other system did not answer the question within $timeout."), record.startedAt)
        val found = answer.found ?: return unknown(step, UnknownWhy.NothingFound, record.startedAt)
        try {
            store.reconcileCompleted(runId, step, found, serializer)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // A run that was finished over its open step takes no record any more, and the answer stands.
            if ((e as? ExecutionConflictException)?.reason != ExecutionConflictReason.RunFinished) {
                return unknown(step, checkFailed("The other system knows the write, and the store did not record it", e), record.startedAt)
            }
        }
        finish()
        return WriteOutcome.Done(found, repeated = entered == null)
    }

    private class Answer<T>(val found: T?)

    /** Finishes the run of a write that is done. A store that fails here loses nothing: the next call finishes it. */
    private suspend fun finish() {
        try {
            store.finishRun(runId)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logWriteNotFinished(runId, id, e)
        }
    }

    /** What run [stored] was used for before, when that is not this write; null when it is. */
    private fun otherWork(stored: StoredRun): String? {
        val other = stored.steps.firstOrNull { it.step.id != id || it.kind != StepKind.Durable }
        val state = stored.run.state as? JsonObject
        if (other != null || stored.approvals.isNotEmpty() || state == null || state.isNotEmpty()) {
            val what = other?.let { "step '${it.step.id}'" } ?: "a turn of an agent"
            return "Run '$runId' already holds $what, and the run of a recorded write holds that write alone. Give write '$id' a " +
                "run id of its own, such as \"$runId-$id\"."
        }
        val earlier = stored.steps.firstOrNull { (it.intent as? JsonObject).textField("boundTo") != bound } ?: return null
        val end = when (earlier) {
            is StepRecord.Started -> "Its outcome is not known"
            is StepRecord.Completed -> "It is done"
            is StepRecord.Failed -> "Nothing took effect"
        }
        return "Write '$id' of run '$runId' was made before with other content (recorded boundTo " +
            "${(earlier.intent as? JsonObject).textField("boundTo")}, this call $bound). $end. A run id is one write on one content: " +
            "for a new write pass a new run id, taken from the business operation and not from a request or a tool call."
    }

    private fun refused(why: String): WriteOutcome.NotDone {
        logWriteRefused(runId, id, why)
        return WriteOutcome.NotDone("$why Nothing ran.", ForTheModel.OTHER_WORK)
    }

    private fun notDone(record: StepRecord.Failed, more: String = ""): WriteOutcome.NotDone {
        val said = recordedMessage(record.error).replace(codeInFront, "")
        val bySelf = (record.error as? JsonObject).textField("type") == ToolException::class.qualifiedName
        return WriteOutcome.NotDone(said + more, if (bySelf) ForTheModel.notDone(said) else ForTheModel.NOT_DONE)
    }

    /** The outcome while another worker holds the run, which [refusal] says until when. */
    private suspend fun stillRunning(refusal: ExecutionConflictException): WriteOutcome<T> {
        val stored = try {
            store.loadRun(runId)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        stored?.let(::otherWork)?.let { return refused(it) }
        val last = stored?.steps?.maxByOrNull { it.step.version }
        if (last is StepRecord.Completed) {
            return WriteOutcome.Done(recordedResult(runId, last.step, last.result, serializer), repeated = entered == null)
        }
        val step = entered ?: (last as? StepRecord.Started)?.step ?: StepKey(id, (last?.step?.version ?: 0) + 1)
        return unknown(step, UnknownWhy.StillRunning, (last as? StepRecord.Started)?.startedAt, refusal.leaseUntil)
    }

    private fun unknown(step: StepKey, why: UnknownWhy, since: Instant?, leaseUntil: Instant? = null): WriteOutcome.Unknown {
        val key = stepIntentId(runId, step)
        logWriteUnknown(runId, step, key, why, since)
        return WriteOutcome.Unknown(key, why, since, leaseUntil, ForTheModel.UNKNOWN)
    }

    private fun checkFailed(what: String, failure: Exception) =
        UnknownWhy.CheckFailed("$what: ${failure.message?.ifBlank { null } ?: failure::class.simpleName ?: "no message"}")
}
