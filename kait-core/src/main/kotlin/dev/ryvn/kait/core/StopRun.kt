package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/**
 * Experimental: what became of a request to stop a run, as the store has it when `stopRun` or `runStop` read it. A request is not
 * a stop: [stopped] says whether the run came to it.
 *
 * The three lists cover the run, the runs of the child agents it handed work to and the turns of a run scope's `turnStep`s.
 * They hold calls to tools; what the `durableStep` blocks of a run scope did is in `loadRun(runId).steps`.
 */
@ExperimentalKaitApi
public class RunStop internal constructor(
    /** The request in force: who asked, why and when, and whether the run can be resumed after it. */
    public val request: StopRequest,
    /**
     * True when neither the run nor one below it is at work: each is finished, waits, or stands before a write that has to be
     * reconciled. While it is false nothing new starts, but a call that had started may still run; read `runStop` again. It stays
     * false for a run whose process is gone until a resume comes to the request, for one that is resumed after a resumable stop,
     * and for one that a worker of a version before 0.3 runs, which does not look for requests.
     */
    public val stopped: Boolean,
    /** The model step, from 0, at which the run came to the request; null while it has not, and for a run that is no turn. */
    public val seenAtStep: Int?,
    /** The writes that took effect, as far as their handlers know. */
    public val completedWrites: List<RunToolCall>,
    /**
     * The writes that were started and have no recorded end: each may have taken effect, or still runs while [stopped] is false. Ask
     * the system it writes to by its [RunToolCall.idempotencyKey], then record what it says with `reconcileCompleted` or
     * `reconcileFailed`.
     */
    public val unknownWrites: List<RunToolCall>,
    /**
     * The calls the model had asked for whose handlers never ran, with [ToolCallOutcome.Rejected]. After a resumable stop a resume
     * still makes them. A read whose process stopped before its result was saved is among them.
     */
    public val notStarted: List<RunToolCall>,
) {
    override fun toString(): String =
        "RunStop(request=$request, stopped=$stopped, seenAtStep=$seenAtStep, completedWrites=$completedWrites, " +
            "unknownWrites=$unknownWrites, notStarted=$notStarted)"
}

/**
 * Experimental: asks run [runId] to stop and returns what the run has done so far. Whichever process runs it, no step of the run
 * starts once the request is stored; a handler that has started is left to end, and its end is recorded. The worker comes to the
 * request before its next model attempt or call.
 *
 * Without [resumable] the run is finished where it stops: a waiting run at once, with the approvals it asked for, so a "yes"
 * given before the stop runs nothing. With [resumable] it comes to rest, `start` or `resume` returns [dev.ryvn.kait.Turn.Stopped],
 * and a later `resume` goes on from the same place. A write without a known outcome keeps a run from finishing: reconcile it, then
 * resume the run, which finishes it without asking the model. In a run scope a step that would start throws
 * [ExecutionConflictException] with [ExecutionConflictReason.StopRequested], and the application decides what follows; call
 * [finishRun] once the scope returned.
 *
 * [by] and [reason] are kept with the request, and are in no event and no model request. The request reaches the runs of the child
 * agents below this one and the turns of its turn steps too. Asking twice changes nothing, except that a request to finish the
 * run replaces a resumable one, so calling this again is safe. A finished run throws [ExecutionConflictException] with
 * [ExecutionConflictReason.RunFinished] unless it has a request, which is returned then; a run the store does not have,
 * [ExecutionConflictReason.RunNotFound]. A store that takes no requests throws [KaitConfigurationException] KAIT-E252.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.stopRun(runId: String, by: String, reason: String? = null, resumable: Boolean = false): RunStop {
    val stops = takingRequests("run '$runId' was not asked to stop")
    val request = stops.requestStop(runId, by, reason, resumable)
    val below = LinkedHashMap<String, List<String>>()
    val next = ArrayDeque(listOf(runId))
    // A child that its parent links and creates after this read looks at its parent's request before it asks its model.
    while (next.isNotEmpty()) {
        val asked = next.removeFirst()
        if (asked in below) continue
        try {
            if (asked != runId) stops.requestStop(asked, request.by, request.reason, request.resumable)
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.RunNotFound && e.reason != ExecutionConflictReason.RunFinished) throw e
            continue
        }
        below[asked] = loadRun(asked)?.let(::openBelow).orEmpty()
        next += below.getValue(asked)
    }
    if (!request.resumable) finishFromBelow(runId, below)
    return runStop(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
}

/**
 * Experimental: what became of the last request to stop run [runId], also once the run is finished; null when nobody asked it to
 * stop, or the store does not have it. It reads the run and the runs below it and changes nothing. A store that takes no requests
 * throws [KaitConfigurationException] KAIT-E252.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.runStop(runId: String): RunStop? {
    val request = takingRequests("run '$runId' was not read").stopRequest(runId) ?: return null
    val runs = LinkedHashMap<String, StoredRun>()
    val notStarted = ArrayList<RunToolCall>()
    val next = ArrayDeque(listOf(runId))
    while (next.isNotEmpty()) {
        val id = next.removeFirst()
        val stored = if (id in runs) continue else loadRun(id) ?: continue
        runs[id] = stored
        val (calls, children) = TurnCheckpoint.leftIn(stored)
        notStarted += calls.map {
            RunToolCall(id, turnStep(it.at.step, it.at.index), it.tool, it.writes ?: false, ToolCallOutcome.Rejected, handlerCalled = false)
        }
        next += children + stored.turnStepRuns()
    }
    val root = runs[runId]?.run ?: return null
    val writes = runs.values.flatMap { it.toolWrites() }.filter { it.handlerCalled }
    return RunStop(
        request,
        stopped = runs.values.all { it.run.status != RunStatus.Running || stopIdIn(it.run.state) != null },
        seenAtStep = TurnCheckpoint.stopStepIn(root.state, request.id)
            ?: TurnCheckpoint.stepOf(root.state).takeIf { it >= 0 && request.seen && root.status == RunStatus.Waiting },
        completedWrites = writes.filter { it.outcome == ToolCallOutcome.Completed },
        unknownWrites = writes.filter { it.outcome == ToolCallOutcome.Unknown },
        notStarted,
    )
}

@OptIn(ExperimentalKaitApi::class)
private fun ExecutionStore.takingRequests(notDone: String): RunStops = this as? RunStops ?: throw KaitConfigurationException(
    "KAIT-E252",
    "This execution store takes no requests to stop a run, so $notDone. Use InMemoryExecutionStore or JdbcExecutionStore. In a store " +
        "that wraps one of them, declare RunStops and delegate to it: class YourStore(private val inner: RunStops) : RunStops by " +
        "inner, with RunLeases and RunRecords as before; in a store of your own, implement requestStop and stopRequest.",
)

/** The runs that [stored] handed work to and may still wait for: the child run of a turn, the turns of a run scope's steps. */
@OptIn(ExperimentalKaitApi::class)
private fun openBelow(stored: StoredRun): List<String> =
    listOfNotNull(TurnCheckpoint.childOf(stored.run.state)) + stored.outcomeUnknown.mapNotNull { it.turnRunId }

/** Finishes the runs [below] run [runId] and then that one, as [finishWaiting] does: a finished run resumes nothing below it. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishFromBelow(runId: String, below: Map<String, List<String>>): Boolean =
    below[runId].orEmpty().map { finishFromBelow(it, below) }.all { it } && finishWaiting(runId)

/**
 * Finishes run [runId] if it still waits, at the version read; true when it is finished then. One that is at work, or that has a
 * write to reconcile, is left to whoever continues it. The worker of a turn that just came to wait gives up its lease right after
 * it saved that, so a run that waits and is still held is tried a few times.
 */
@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishWaiting(runId: String): Boolean {
    val tries = ToolAttempts(FINISH_TRIES)
    while (true) {
        val attempt = tries.enter()
        try {
            return finishAtRest(runId)
        } catch (e: ExecutionConflictException) {
            when (e.reason) {
                // Someone resumed it meanwhile and comes to the request.
                ExecutionConflictReason.StaleVersion, ExecutionConflictReason.RunFinished -> return false
                ExecutionConflictReason.StepRunning -> if (!tries.remaining()) return false
                else -> throw e
            }
        }
        delay(retryDelay(FIRST_FINISH_WAIT, FINISH_WAIT_CAP, attempt))
    }
}

@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.finishAtRest(runId: String): Boolean {
    val read = loadRun(runId) ?: return true
    if (read.run.status == RunStatus.Finished) return true
    if (read.run.status != RunStatus.Waiting) return false
    val stored = settleTurnSteps(read)
    if (stored.outcomeUnknown.isNotEmpty()) return false
    val state = stored.run.state
    val last = if (state !is JsonObject || !TurnCheckpoint.isTurn(state)) {
        state
    } else {
        val receipt = TurnCheckpoint.parentOf(state)?.let {
            receiptOfAbandoned(stored, recordCode(ExecutionConflictException(runId, ExecutionConflictReason.StopRequested)))
        }
        TurnCheckpoint.abandoned(stored, by = "finishRun", receipt, stopSeen(runId, state))
    }
    val finish: suspend () -> Unit = { saveRun(runId, RunStatus.Finished, last, stored.run.version) }
    if (this is RunLeases && TurnCheckpoint.isLeased(state)) withRunLease(runId) { finish() } else finish()
    return true
}
