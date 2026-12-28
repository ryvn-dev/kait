package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How often in all [finishRun] reads and saves a run that other writers keep changing. */
internal const val FINISH_TRIES = 5

internal val FIRST_FINISH_WAIT: Duration = 20.milliseconds

internal val FINISH_WAIT_CAP: Duration = 200.milliseconds

/**
 * Experimental: marks run [runId] finished, so that [ExecutionStore.listResumableRuns] no longer lists it and nothing
 * changes it again; the steps and approvals it recorded stay readable. A run scope never does this itself, because it
 * cannot know that no other scope of the run follows: call it once the last one returned. A finished run is left as it
 * is, so calling it again does nothing.
 *
 * The run is saved at the version read, and read again when another writer changed it meanwhile, five times in all;
 * then that conflict (KAIT-E126, `StaleVersion`) is thrown. A run this store does not hold throws `RunNotFound`. A run
 * with a started step throws `StepOutcomeUnknown` naming the step, because a finished run takes no record of what that
 * step did: reconcile it first, or pass [evenWithStartedSteps] to give up on ever recording it. A run with a turn step
 * whose turn is still open throws KAIT-E255, which names that turn's run: open the run scope again, or end both with
 * [stopRun]. A leased run is finished under its lease, which this call takes when the caller holds none; while another
 * worker holds it, the call throws `StepRunning`, with the end of that lease in `leaseUntil`.
 *
 * The state of a run scope is kept. A turn's state is reduced to its owner, the tools of the calls it had not started and
 * the ids of its child runs, as [finishExpiredTurns] does: its history and calls are dropped, and a later `resume` of it
 * gets `RunFinished`. Runs of child agents below it are not finished.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.finishRun(runId: String, evenWithStartedSteps: Boolean = false): Unit =
    underOwnLease(runId) { finishRead(runId, evenWithStartedSteps) }

@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishRead(runId: String, evenWithStartedSteps: Boolean) {
    val tries = ToolAttempts(FINISH_TRIES)
    while (true) {
        val attempt = tries.enter()
        val read = loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        if (read.run.status == RunStatus.Finished) return
        try {
            val stored = settleTurnSteps(read)
            val started = stored.outcomeUnknown.firstOrNull()
            if (started != null && !evenWithStartedSteps) throw openStep(stored, started)
            val state = stored.run.state
            val last = if (state is JsonObject && TurnCheckpoint.isTurn(state)) {
                TurnCheckpoint.abandoned(stored, by = "finishRun", stop = stopSeen(runId, state))
            } else {
                state
            }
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

/**
 * Runs [block], which changes run [runId], under the run's lease: the one the caller holds, one taken for [block] when the
 * run is leased and the caller holds none, and none for a run that is not leased. A finished run has no lease to take, so
 * [block] runs without one and says itself what a finished run means to it.
 */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <T> ExecutionStore.underOwnLease(runId: String, block: suspend () -> T): T {
    if (this !is RunLeases || mayChange(runId)) return block()
    var held = false
    return try {
        withRunLease(runId) {
            held = true
            block()
        }
    } catch (e: ExecutionConflictException) {
        if (held || e.reason != ExecutionConflictReason.RunFinished) throw e
        block()
    }
}

/** True when the calling coroutine holds the lease of run [runId], or the run is not leased. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun RunLeases.mayChange(runId: String): Boolean =
    try {
        checkRunLease(runId)
        true
    } catch (e: ExecutionConflictException) {
        if (e.reason != ExecutionConflictReason.StaleVersion) throw e
        false
    }

/** Why [run] cannot be finished over [started]: a turn that is still open, or a step without a known outcome. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.openStep(run: StoredRun, started: StepRecord.Started): Exception {
    val runId = run.run.runId
    val turn = started.turnRunId?.let { loadRun(it) } ?: return stepConflict(
        runId, ExecutionConflictReason.StepOutcomeUnknown, started.step, startedHere = false, leaseUntil = leaseEnd(started),
    )
    return turnStillOpen(
        runId, started.step, turn.run.runId, turn.run.status, "finishRun",
        ", or end both with stopRun. finishRun(runId, evenWithStartedSteps = true) finishes this run alone",
    )
}
