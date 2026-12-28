package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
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
 * A turn that waits for an approval of a child agent's run is finished with every child run below it, when all of them
 * meet these conditions; only the root turn's id is returned.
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
            val asked = approval.binding.runId
            val runId = rootOf(asked) ?: continue
            if (runId != asked && read.add(asked)) finishOrphan(asked, runId, cutoff)
            if (read.add(runId) && finishIfExpired(runId, cutoff)) {
                finished += runId
                if (finished.size == limit) break
            }
        }
    }
    return finished
}

/** The root run above [runId], which is itself unless it is a child run; null when a run on the way cannot be read. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.rootOf(runId: String): String? {
    var current = runId
    repeat(MAX_CHILD_DEPTH) {
        if (!isChildRunId(current)) return current
        val state = loadRun(current)?.run?.state ?: return null
        current = TurnCheckpoint.parentOf(state) ?: return current.takeIf { TurnCheckpoint.isLegacy(state) }
    }
    return current.takeUnless(::isChildRunId)
}

/**
 * Finishes turn [runId] when it and every child run below it [waits] with nothing left to decide, the root first: once
 * it is finished nothing resumes the runs below it, so what a stop leaves of them the next sweep finishes as orphans.
 */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishIfExpired(runId: String, cutoff: Instant): Boolean {
    val tree = ArrayList<StoredRun>()
    var next: String? = runId
    while (next != null) {
        val stored = loadRun(next)
        // A child its parent linked and did not create yet, or one that finished, holds nothing that still waits.
        if (tree.isNotEmpty() && (stored == null || stored.run.status == RunStatus.Finished)) break
        if (stored == null || !waits(stored, cutoff)) return false
        tree += stored
        next = TurnCheckpoint.childOf(stored.run.state)
    }
    if (tree.all { it.approvals.isEmpty() }) return false
    if (!finishTurn(tree.first())) return false
    for (child in tree.drop(1)) finishTurn(child)
    return true
}

/** Finishes child run [runId], which waits, once its root run [rootId] is finished or gone, so no run can resume it any more. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishOrphan(runId: String, rootId: String, cutoff: Instant) {
    val root = loadRun(rootId)
    if (root != null && root.run.status != RunStatus.Finished) return
    val stored = loadRun(runId) ?: return
    if (waits(stored, cutoff)) finishTurn(stored)
}

/** True for a turn that waits, none of whose calls has an unknown outcome and none of whose approvals is live after [cutoff]. */
@OptIn(ExperimentalKaitApi::class)
private fun waits(stored: StoredRun, cutoff: Instant): Boolean {
    val state = stored.run.state as? JsonObject ?: return false
    return stored.run.status == RunStatus.Waiting && TurnCheckpoint.isTurn(state) &&
        stored.steps.none { it is StepRecord.Started } && stored.approvals.all { it.expiresAt.isBefore(cutoff) }
}

/** Saves [stored] finished at the version it was read at, its history dropped; false when a resume changed it meanwhile. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishTurn(stored: StoredRun): Boolean {
    val runId = stored.run.runId
    val state = stored.run.state
    val finish: suspend () -> Unit = {
        saveRun(runId, RunStatus.Finished, TurnCheckpoint.abandoned(stored, by = "expiry"), stored.run.version)
    }
    return try {
        // A turn that was started under a lease is leased for good, so it is finished under one.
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
