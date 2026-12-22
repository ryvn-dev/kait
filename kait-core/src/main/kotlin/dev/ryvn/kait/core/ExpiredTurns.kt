package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.time.Duration

/**
 * Experimental: finishes, at most [limit] per call, the turns paused for a person that nobody continued, and returns
 * their run ids. A turn is finished when it waits (no resume holds it), none of its calls has a start without an
 * outcome, and every approval it requested expired more than [grace] before the store's time, whether nobody decided
 * it or it was decided and the turn never resumed: no write of it can start any more. Each is saved finished in one
 * compare-and-set at the version read, its history, calls and arguments dropped as a completed turn's are; a turn a
 * resume changed meanwhile is left for a later call. A later `resume`, `decide`, `pendingApprovals` or store decision
 * on it gets [ExecutionConflictException] with reason `RunFinished`, as on any finished turn, and
 * [ExecutionStore.listApprovals] no longer lists its approvals; [ExecutionStore.loadRun] still reads them.
 *
 * Kait starts no thread for this: call it from the application's scheduler, as often as it needs, from one process or
 * several; a turn is finished once. A run that is not a turn, such as one `callAfterApproval` waits in, is never
 * finished here.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.finishExpiredTurns(grace: Duration, limit: Int = 100): List<String> {
    require(grace.isFinite() && !grace.isNegative()) { "grace must be zero or more, and finite; got $grace." }
    require(limit > 0) { "limit must be positive; got $limit." }
    val cutoff = now().minusMillis(grace.inWholeMilliseconds)
    val finished = ArrayList<String>()
    val read = HashSet<String>()
    var after: ApprovalRecord? = null
    while (finished.size < limit) {
        val page = listApprovals(SWEEP_PAGE, after, expiresBefore = cutoff)
        if (page.isEmpty()) break
        after = page.last()
        for (approval in page) {
            val runId = approval.binding.runId
            if (read.add(runId) && finishIfExpired(runId, cutoff)) {
                finished += runId
                if (finished.size == limit) break
            }
        }
    }
    return finished
}

@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishIfExpired(runId: String, cutoff: Instant): Boolean {
    val stored = loadRun(runId) ?: return false
    val state = stored.run.state as? JsonObject ?: return false
    // A child run ends only through its root run, which resumes it and reads its receipt.
    if (isChildRunId(runId) && !TurnCheckpoint.isLegacy(state)) return false
    if (stored.run.status != RunStatus.Waiting || !TurnCheckpoint.isTurn(state)) return false
    if (stored.steps.any { it is StepRecord.Started }) return false
    if (stored.approvals.isEmpty() || stored.approvals.any { !it.expiresAt.isBefore(cutoff) }) return false
    val finish: suspend () -> Unit = {
        saveRun(runId, RunStatus.Finished, TurnCheckpoint.finished(TurnCheckpoint.ownerOf(state)), stored.run.version)
    }
    return try {
        // A delegating turn is leased for good, so it is finished under its lease.
        if (this is RunLeases && TurnCheckpoint.isLeased(state)) withRunLease(runId) { finish() } else finish()
        true
    } catch (e: ExecutionConflictException) {
        if (e.reason != ExecutionConflictReason.StaleVersion && e.reason != ExecutionConflictReason.RunFinished &&
            e.reason != ExecutionConflictReason.StepRunning
        ) {
            throw e
        }
        false
    }
}

private const val SWEEP_PAGE = 100
