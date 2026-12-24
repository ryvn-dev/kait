package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How often in all [finishRun] reads and saves a run that other writers keep changing. */
private const val FINISH_TRIES = 5

private val FIRST_FINISH_WAIT: Duration = 20.milliseconds

private val FINISH_WAIT_CAP: Duration = 200.milliseconds

/**
 * Experimental: marks run [runId] finished, so that [ExecutionStore.listResumableRuns] no longer lists it and nothing
 * changes it again; the steps and approvals it recorded stay readable. A run scope never does this itself, because it
 * cannot know that no other scope of the run follows: call it once the last one returned. A finished run is left as it
 * is, so calling it again does nothing.
 *
 * The run is saved at the version read, and read again when another writer changed it meanwhile, five times in all;
 * then that conflict (KAIT-E126, `StaleVersion`) is thrown. A run this store does not hold throws `RunNotFound`. A run
 * with a started step throws `StepOutcomeUnknown` naming the step, because a finished run takes no record of what that
 * step did: reconcile it first, or pass [evenWithStartedSteps] to give up on ever recording it. Inside
 * [dev.ryvn.kait.RunLeases.withRunLease] the run is finished under that lease; a leased run is refused outside one.
 *
 * The state of a run scope is kept. A turn's state is reduced to its owner, the tools of the calls it had not started and
 * the ids of its child runs, as [finishExpiredTurns] does: its history and calls are dropped, and a later `resume` of it
 * gets `RunFinished`. Runs of child agents below it are not finished.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.finishRun(runId: String, evenWithStartedSteps: Boolean = false) {
    val tries = ToolAttempts(FINISH_TRIES)
    while (true) {
        val attempt = tries.enter()
        val stored = loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        if (stored.run.status == RunStatus.Finished) return
        val started = stored.outcomeUnknown.firstOrNull()
        if (started != null && !evenWithStartedSteps) {
            throw stepConflict(
                runId, ExecutionConflictReason.StepOutcomeUnknown, started.step, startedHere = false, leaseUntil = leaseEnd(started),
            )
        }
        val state = stored.run.state
        val last = if (state is JsonObject && TurnCheckpoint.isTurn(state)) {
            TurnCheckpoint.abandoned(stored, by = "finishRun", stop = stopSeen(runId, state))
        } else {
            state
        }
        try {
            saveRun(runId, RunStatus.Finished, last, stored.run.version)
            return
        } catch (e: ExecutionConflictException) {
            // A stale version without an expected one is a missing lease, which reading again does not bring back.
            val changed = e.reason == ExecutionConflictReason.StaleVersion && e.expectedVersion != null
            if (!(changed || e.reason == ExecutionConflictReason.RunFinished) || !tries.remaining()) throw e
        }
        delay(retryDelay(FIRST_FINISH_WAIT, FINISH_WAIT_CAP, attempt))
    }
}
