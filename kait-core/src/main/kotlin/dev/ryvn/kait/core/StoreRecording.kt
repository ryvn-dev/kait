@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoreConnectionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How often in all the runtime makes one record call that the store fails with a [StoreConnectionException]. */
internal const val RECORD_TRIES: Int = 3

private val FIRST_RECORD_WAIT: Duration = 200.milliseconds

/**
 * Records step [step] of run [runId] as [outcome] ("completed" or "failed") with [write], repeated while the store
 * fails. When no try gets through, KAIT-E143 says that what the step did is recorded nowhere.
 */
internal suspend fun recordOutcome(runId: String, step: StepKey, outcome: String, write: suspend () -> Long): Long =
    despiteStoreFailures(runId, step, write) { tries ->
        "Step '${step.id}' version ${step.version} of run '$runId' could not be recorded as $outcome: the store " +
            "failed in $tries, so what the step did is recorded nowhere unless loadRun shows it. A step left " +
            "started is never run again. Once the store answers, ask the other system by your idempotency key, then " +
            "record what it says with reconcileCompleted or reconcileFailed."
    }

/**
 * Records the end of read step [step] of run [runId] with [write], repeated while the store fails. Whether any try got
 * through is the caller's to read.
 */
internal suspend fun recordReadEnd(runId: String, step: StepKey, write: suspend () -> Long): Long =
    despiteStoreFailures(runId, null, write) { tries ->
        "The end of read step '${step.id}' version ${step.version} of run '$runId' could not be recorded: the store " +
            "failed in $tries."
    }

/** Records an event of [kind] for run [runId] with [write], repeated while the store fails. */
internal suspend fun recordEvent(runId: String, kind: String, write: suspend () -> Unit): Unit =
    despiteStoreFailures(runId, null, write) { tries ->
        "Event '$kind' of run '$runId' could not be recorded: the store failed in $tries, so it is recorded " +
            "nowhere unless runRecord shows it. Open the run again with the same run id once the store answers."
    }

/**
 * Runs [record], which records an end that is known and changes nothing when it is repeated. When a cancellation of the
 * call cuts it off, it runs once more though the call is cancelled, for at most [QUIET_BOUND]; the cancellation is
 * thrown only when that did not record the end either.
 */
internal suspend fun recordKnownEnd(record: suspend () -> Unit) {
    try {
        record()
    } catch (e: CancellationException) {
        if (cancelledInside(e)) throw e
        val recorded = try {
            withContext(NonCancellable) { withTimeoutOrNull(QUIET_BOUND) { record() } } != null
        } catch (again: Throwable) {
            if (isFatal(again)) throw again
            e.addSuppressed(again)
            false
        }
        if (!recorded) throw e
    }
}

/**
 * Runs [write], a change the store takes once however often it is repeated, again after each [StoreConnectionException],
 * at most [RECORD_TRIES] times in all and after a tool retry's waits; one that would outlive the run is not started.
 */
private suspend fun <T> despiteStoreFailures(
    runId: String,
    step: StepKey?,
    write: suspend () -> T,
    message: (tries: String) -> String,
): T {
    val attempts = ToolAttempts(RECORD_TRIES)
    val earlier = mutableListOf<Throwable>()
    while (true) {
        val attempt = attempts.enter()
        val lost = try {
            return write()
        } catch (e: StoreConnectionException) {
            e
        }
        val wait = if (attempts.remaining()) toolRetryDelay(FIRST_RECORD_WAIT, attempt) else null
        if (wait == null || outlivesRun(wait)) {
            val tries = if (attempt == 1) "1 try" else "$attempt tries"
            throw StoreConnectionException(runId, step, message(tries), lost.cause ?: lost).after(earlier)
        }
        logRecordRetry(runId, step, lost, attempt, wait)
        earlier += lost
        delay(wait)
    }
}
