@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ReadStepFailedException
import dev.ryvn.kait.ReadStepFailure
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Marks the coroutines of the block of read step [step] of the run scope that holds [state]. */
internal class ReadStepElement(val state: DurableRunState, val step: StepKey) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReadStepElement>
}

/** KAIT-E146 when the current coroutine is in the block of a read step, where [what] must not start. */
internal suspend fun refuseInReadStep(what: String) {
    currentCoroutineContext()[ReadStepElement]?.let { throw writeInReadStep(it.state.runId, it.step, what) }
}

/** KAIT-E146: [what] can write, and the block of read step [step] may run again, so it did not start. */
internal fun writeInReadStep(runId: String, step: StepKey, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E146",
    "$what was called in the block of read step '${step.id}' version ${step.version} of run '$runId', so it did not " +
        "run: a read step may run its block again, which would repeat the write. Call it after the read step, with what " +
        "the read step returned; a write that must not be lost or repeated goes in a durableStep.",
)

/**
 * One call of read step [key], bound to the [boundToHash] [bound]: hands back the recorded end, or runs the block and
 * records how it ended. No start is recorded, so what `startStep` checks for a durable step is checked here, before the
 * block and before each repeat.
 */
internal class ReadStepCall<T>(
    private val state: DurableRunState,
    private val key: StepKey,
    private val bound: String,
    private val serializer: KSerializer<T>,
) {
    suspend fun run(retry: ToolRetryPolicy, block: suspend () -> T): T {
        state.mutex.withLock {
            val stored = state.loadOrCreate()
            stored.readRecord(key)?.let { record ->
                // A finished run has no worker to fence, and its lease is gone: what it recorded stays readable.
                if (stored.run.status != RunStatus.Finished) state.checkLease()
                return recorded(record)
            }
            requireOpen(stored)
            // Entered before anything suspends: another scope of this process that begins the same step is told so.
            if (!state.enterIfFree(key)) throw stepConflict(state.runId, ExecutionConflictReason.StepRunning, key, startedHere = false, null)
            try {
                state.recorder?.useConfiguration()
            } catch (e: Throwable) {
                state.leave(key)
                throw e
            }
        }
        try {
            val result = attempt(retry, block)
            val encoded = try {
                encodedResult(serializer, result)
            } catch (e: Exception) {
                throw recordedAsFailed(ReadStepFailure.ResultNotEncodable, unencodable(e), attempts = null)
            }
            store(readResultPayload(key, bound, encoded), completed = true)
            return result
        } finally {
            state.leave(key)
        }
    }

    /** Refuses to run the block for a run that is finished or was asked to stop, that another process moved on, or whose lease is not held. */
    private suspend fun requireOpen(stored: StoredRun) {
        val refusal = when {
            stored.run.status == RunStatus.Finished -> ExecutionConflictReason.RunFinished
            stored.run.version != state.version -> ExecutionConflictReason.StaleVersion
            else -> null
        }
        if (refusal != null) {
            throw ExecutionConflictException(
                state.runId, refusal, expectedVersion = state.version, actualVersion = stored.run.version, step = null, approvalId = null,
            )
        }
        state.checkLease()
        state.working(stored.run)
        state.requireNoStop(key)
    }

    /** Runs [block] until an attempt returns, or a failure ends the call: recorded when it is final, as it is otherwise. */
    private suspend fun attempt(retry: ToolRetryPolicy, block: suspend () -> T): T {
        val policy = retry as? ToolRetryPolicy.Transient
        val attempts = ToolAttempts(policy?.maxAttempts ?: 1)
        val earlier = mutableListOf<Throwable>()
        while (true) {
            val attempt = attempts.enter()
            val failure = try {
                return block()
            } catch (e: Throwable) {
                if (isFatal(e) || (e is CancellationException && !currentCoroutineContext().isActive)) throw e
                e
            }
            if (failure is ToolException || failure is ToolDeniedException) {
                throw recordedAsFailed(ReadStepFailure.Permanent, failure.after(earlier), attempt)
            }
            val repeatable = policy != null && mayPass(failure)
            if (repeatable && !attempts.remaining()) {
                logReadRetriesExhausted(state.runId, key, failure, attempt)
                throw recordedAsFailed(ReadStepFailure.RetriesUsedUp, failure.after(earlier), attempt)
            }
            val wait = policy?.takeIf { repeatable }?.let { toolRetryDelay(it.initialBackoff, attempt) }
            if (wait == null || outlivesRun(wait)) {
                state.recorder?.stepThrew(key, failure)
                throw failure.after(earlier)
            }
            logReadRetry(state.runId, key, failure, attempt, wait)
            earlier += failure
            delay(wait)
            try {
                state.mutex.withLock { requireOpen(state.loadOrCreate()) }
            } catch (e: Throwable) {
                throw e.after(earlier)
            }
        }
    }

    /** Records the step as failed for [end] and returns [failure] to throw, with what kept it from being recorded suppressed. */
    private suspend fun recordedAsFailed(end: ReadStepFailure, failure: Throwable, attempts: Int?): Throwable {
        state.recorder?.stepThrew(key, failure)
        try {
            store(readFailurePayload(key, bound, end, failure, attempts), completed = false)
        } catch (notStored: Throwable) {
            if (isFatal(notStored)) throw notStored
            failure.addSuppressed(notStored)
        }
        return failure
    }

    /**
     * Stores the end [payload] of the step. A save that failed may have been taken all the same, so the run is read again
     * before the end is said to be not stored (KAIT-E147).
     */
    private suspend fun store(payload: JsonObject, completed: Boolean) {
        try {
            recordKnownEnd { state.mutex.withLock { state.recordRead(key, payload, completed) } }
        } catch (e: Throwable) {
            if (isFatal(e) || (e is CancellationException && !currentCoroutineContext().isActive)) throw e
            if (state.mutex.withLock { state.tookRead(key, payload) }) return
            throw ReadStepNotStoredException(state.runId, key, e)
        }
    }

    /** What [record] gives this call: its result, or [ReadStepFailedException]; KAIT-E133 when it is of other input. */
    private fun recorded(record: StepRecord): T {
        val fields = record.end as JsonObject
        val recordedBound = fields.textField("boundTo")
        if (recordedBound == null || fields.numberField("version") != key.version) throw unreadable("it does not name this version and its input", null)
        if (recordedBound != bound) {
            throw KaitConfigurationException(
                "KAIT-E133",
                "Read step '${key.id}' version ${key.version} of run '${state.runId}' is recorded for other input (recorded " +
                    "boundTo $recordedBound, this call $bound), so the block did not run and no recorded result was " +
                    "returned. A step id and version are one piece of work on one input: for new input use a new step id " +
                    "or version, or a new run id.",
            )
        }
        if (record is StepRecord.Failed) {
            val end = ReadStepFailure.entries.find { it.name == fields.textField("end") } ?: throw unreadable("it names no failure this version knows", null)
            throw ReadStepFailedException(state.runId, key, end, recordedMessage(fields))
        }
        val result = fields["result"] ?: throw unreadable("it has no result", null)
        return try {
            Json.decodeFromJsonElement(serializer, result)
        } catch (e: Exception) {
            throw unreadable("its result does not decode with the step's serializer", e)
        }
    }

    private fun unreadable(problem: String, cause: Throwable?): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E132",
        "Read step '${key.id}' version ${key.version} of run '${state.runId}' has a record that cannot be read as " +
            "${serializer.descriptor.serialName}: $problem. So nothing was returned and the block did not run. A record is " +
            "final: raise the step's version to run the block again.",
        cause,
    )

    private fun unencodable(cause: Throwable): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E132",
        "Read step '${key.id}' version ${key.version} of run '${state.runId}' returned a value that " +
            "${serializer.descriptor.serialName} cannot encode, so nothing was returned. That is a final failure: once it is " +
            "recorded the block is not run again. Make the step return a value its serializer encodes, such as a finite " +
            "number, and raise its version.",
        cause,
    )
}

/**
 * Whether another attempt of a read step's block that failed with [error] could end otherwise: no for a setup error, a
 * budget or limit that stays used up, a request the provider will refuse again, a cancelled job of the block's own, and
 * what a store or a recorded step says, which no attempt changes.
 */
private fun mayPass(error: Throwable): Boolean = when (error) {
    is KaitConfigurationException, is BudgetExceededException, is LimitExceededException, is ExecutionConflictException,
    is StoreConnectionException, is ReadStepNotStoredException, is ReadStepFailedException,
    -> false
    is ProviderException -> FailureRules.transient(error)
    else -> !(error is KaitException && error.outcome == RunOutcome.UnknownOutcome) &&
        ((error as? CutOffException)?.cause ?: error).let { it !is CancellationException || it is TimeoutCancellationException } &&
        attemptRetryable(error)
}
