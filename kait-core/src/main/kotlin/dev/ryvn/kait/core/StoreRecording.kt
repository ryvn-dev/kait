@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoreConnectionException
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How often in all the runtime makes one record call whose connection the store loses. */
internal const val RECORD_TRIES: Int = 3

private val FIRST_RECORD_WAIT: Duration = 200.milliseconds

/**
 * Records step [step] of run [runId] as [outcome] ("completed" or "failed") with [write], repeated while the store
 * loses its connection. When no try gets through, KAIT-E143 says that what the step did is recorded nowhere.
 */
internal suspend fun recordOutcome(runId: String, step: StepKey, outcome: String, write: suspend () -> Long): Long =
    despiteLostConnections(runId, step, write) { tries ->
        "Step '${step.id}' version ${step.version} of run '$runId' could not be recorded as $outcome: the store lost its " +
            "connection in $tries, so what the step did is recorded nowhere unless loadRun shows it. A step left " +
            "started is never run again. Once the store answers, ask the other system by your idempotency key, then " +
            "record what it says with reconcileCompleted or reconcileFailed."
    }

/** Records an event of [kind] for run [runId] with [write], repeated while the store loses its connection. */
internal suspend fun recordEvent(runId: String, kind: String, write: suspend () -> Unit): Unit =
    despiteLostConnections(runId, null, write) { tries ->
        "Event '$kind' of run '$runId' could not be recorded: the store lost its connection in $tries, so it is recorded " +
            "nowhere unless runRecord shows it. Open the run again with the same run id once the store answers."
    }

/**
 * Runs [write], a change the store takes once however often it is repeated, again after each [StoreConnectionException],
 * at most [RECORD_TRIES] times in all and after a tool retry's waits; one that would outlive the run is not started.
 */
private suspend fun <T> despiteLostConnections(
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
