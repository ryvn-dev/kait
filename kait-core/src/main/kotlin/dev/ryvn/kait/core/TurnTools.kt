@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.time.Duration

/**
 * The tool calls of a turn, a run that can pause for a person, run through [pipeline]: [failures] is the agent's
 * `throwOnToolError`, [runTimeout] its run timeout, from which the default approval lease follows, [pendingApproval]
 * describes an approval the turn waits for, [needsPerson] asks a tool's `onlyWhen` about a call after the turn's earlier
 * ones, and [reasonOf] is its `because`, null for a rule that reads each call alone.
 */
internal class TurnTools<C>(
    private val pipeline: ToolPipeline<C>,
    private val toolsByName: Map<String, Tool>,
    private val failures: ToolFailureMode,
    private val runTimeout: Duration?,
    private val pendingApproval: (String, String, String, JsonObject, ApprovalBinding, Instant) -> PendingApproval,
    private val needsPerson: suspend (ToolAdmission.NeedsApproval, List<JsonObject>) -> Boolean,
    private val reasonOf: (Tool) -> ((JsonObject, List<JsonObject>) -> String)?,
    private val childCalls: ChildCalls<C>? = null,
) {
    /** Reads recorded calls back and runs the writes no person is asked about. */
    private val ungated = ApprovalCalls(approvalLease(runTimeout)) { _, _, _ ->
        throw IllegalStateException("A recorded call runs, and is read back, without the approval gate.")
    }

    /**
     * The calls of a new step of [turn], entered as [at], that need no person though their tool has an approval: those its
     * `allow` lets through and its `onlyWhen` is false for. Asked in call order before the turn keeps the step, each call
     * after the ones before it, which count though none has run. A condition that throws needs a person, and so does a
     * call `allow` denies, which the step refuses without asking one, and a call that goes over a limit of its tool by what
     * [room] says is left.
     */
    suspend fun unasked(turn: TurnSession, at: TurnCheckpoint.Tools, context: C, room: LimitRoom): Set<Int> {
        if (childCalls != null && at.calls.any { childCalls.delegates(it.name) }) return emptySet()
        val refused = mutableSetOf<Int>()
        val earlier = if (at.calls.any(::counts)) earlierCalls(turn, at, refused) else null
        // What a call leaves of a limit matters only where a person can let one go over it: any other start is refused.
        val asksOver = at.calls.any { call -> toolsByName[call.name]?.let { it.approval != null && it.limits.isNotEmpty() } == true }
        return at.calls.indices.filterTo(mutableSetOf()) { index ->
            currentCoroutineContext().ensureActive()
            val call = at.calls[index]
            val tool = toolsByName[call.name]?.takeIf { call.argumentsError == null } ?: return@filterTo false
            val conditional = tool.approval?.conditional == true
            val counted = asksOver && tool.limits.isNotEmpty()
            if (!conditional && !counted) return@filterTo false
            val admitted = tool.admit(call.arguments, context)
            val over = counted && room.goesOver(index, pipeline.claims(admitted), canAsk = tool.approval != null)
            if (!conditional) return@filterTo false
            val admission = admitted as? ToolAdmission.NeedsApproval
            if (admission == null) refused += index
            admission != null && !over && !ruleAsks(turn, tool, admission, index, earlier)
        }
    }

    /**
     * The [unasked] calls of a resumed step [at] is at that still need no person. A rule that counts the turn's earlier
     * calls is asked again while no write of the step was started, since an approver may have raised one of them. It can
     * only add a person, and one it added on an earlier resume stays: that call's step has an approval.
     */
    private suspend fun stillUnasked(turn: TurnSession, at: TurnCheckpoint.Tools, context: C): Set<Int> {
        val counted = at.unasked.filter { it !in at.results && counts(at.calls[it]) }.sorted()
        if (counted.isEmpty()) return at.unasked
        val stored = turn.durable.mutex.withLock { turn.durable.loadOrCreate() }
        val step = at.progress.step
        val asked = counted.filterTo(mutableSetOf()) { index -> stored.approvals.any { it.binding.step == turnStep(step, index) } }
        if (!stored.wroteIn(turnStep(step, 0))) {
            val earlier = EarlierCalls(stored, at, turn.durable.store.now())
            for (index in counted - asked) {
                currentCoroutineContext().ensureActive()
                val tool = toolsByName.getValue(at.calls[index].name)
                // One the tool's own check refuses now is refused where it would run.
                val admission = tool.admit(at.calls[index].arguments, context) as? ToolAdmission.NeedsApproval ?: continue
                if (ruleAsks(turn, tool, admission, index, earlier)) asked += index
            }
        }
        return at.unasked - asked
    }

    /** Whether the rule of the tool [call] is to counts the turn's earlier calls. */
    private fun counts(call: ToolCall): Boolean = toolsByName[call.name]?.let(reasonOf) != null

    private suspend fun earlierCalls(turn: TurnSession, at: TurnCheckpoint.Tools, refused: Set<Int> = emptySet()): EarlierCalls =
        EarlierCalls(turn.durable.mutex.withLock { turn.durable.loadOrCreate() }, at, turn.durable.store.now(), refused)

    /** Whether the `onlyWhen` of [tool] asks a person about call [index]; it does when it throws or cannot count [earlier]. */
    private suspend fun ruleAsks(
        turn: TurnSession,
        tool: Tool,
        admission: ToolAdmission.NeedsApproval,
        index: Int,
        earlier: EarlierCalls?,
    ): Boolean {
        val runId = turn.durable.runId
        val before = if (reasonOf(tool) != null) earlier?.before(index) else emptyList()
        if (before == null) {
            logUncountedCall(runId, tool.name)
            return true
        }
        return try {
            needsPerson(admission, before)
        } catch (e: Exception) {
            if (e is CancellationException && !cancelledInside(e)) throw e
            logConditionFailure(runId, tool.name, e)
            true
        }
    }

    /**
     * Runs the tool calls of one model step of a turn, after [known] ones, which already have a result. A call of a resumed
     * step whose step has a record is read back from it before anything is asked about it, and one that started without an
     * end stops the turn before any other call runs. A call needs a
     * person when its tool has an approval and it is not one of the [kept] ones, which the turn needed none for; a resume
     * may find that one needs a person after all ([stillUnasked]), and saves that with the pause. An approval of one of the
     * [overLimit] calls lets it go over the limits named there; every other call is held to its tool's limits. When a call
     * needs a person, the step is settled first: its reads and unknown calls run in call order, and every call that needs
     * a person is checked against the approvals of the run, each binding compared with the one [settled] at the pause
     * (a difference refuses the step before any write); an approval is requested for each one without. While one is
     * pending no write runs and the turn pauses: [checkpoint] with the results and bindings so far is saved, the pending
     * approvals are put on [turn], and the return is null. Then the writes run in call order, and nothing pauses again:
     * an approved write runs under its approval, a rejected or expired one gets its result, one whose binding changed
     * since, as after an earlier write of the step, is refused, and every other write runs recorded, so a resumed turn
     * reads its result back. A step that calls a child agent goes to [ChildCalls], with the [link] the turn saved
     * for that call before it stopped. In a turn that was asked to stop, no call starts any more: that throws
     * [DurableRunState.stopRefusal], and [TurnSession.stopsAt] says where the step stands.
     */
    suspend fun execute(
        turn: TurnSession,
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visible: Set<String>?,
        step: Int,
        known: Map<Int, ToolResult>,
        settled: Map<Int, ApprovalBinding>,
        link: ParentLink?,
        kept: Set<Int>,
        overLimit: Map<Int, OverLimit>,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint.Tools,
    ): List<ToolResult>? {
        if (childCalls != null && calls.any { childCalls.delegates(it.name) }) {
            return childCalls.execute(turn, calls, context, emit, visible, step, known, link, checkpoint)
        }
        // A store that keeps no totals is refused before any call of the step runs.
        calls.firstNotNullOfOrNull { call -> toolsByName[call.name]?.limits?.takeIf { it.isNotEmpty() }?.let { call.name } }
            ?.let { turn.durable.requireTotals("total:$it") }
        val results = known.mapValues { (index, result) -> result.withToolCallId(calls[index].id) }.toMutableMap()
        val bindings = settled.toMutableMap()
        val unannounced = mutableSetOf<Int>()
        var unasked = kept
        turn.stopsAt = {
            // A write whose outcome is not known is read again from its step, which a person reconciles.
            val known = results.filterValues { it.outcome != ToolCallOutcome.Unknown }
            keepRecordedEnds(turn, calls, step, known.keys)
            checkpoint(known, bindings).withUnasked(unasked)
        }
        val resumedStep = (turn.restored as? TurnCheckpoint.Tools)?.progress?.step == step
        if (resumedStep) {
            turn.durable.requireNoStop()
            for ((index, call) in calls.withIndex()) {
                if (index in results) continue
                val recorded = ungated.recorded(turn.durable, call, turnStep(step, index), settled[index]) ?: continue
                results[index] = recorded.result.withToolCallId(call.id)
            }
            unasked = stillUnasked(turn, checkpoint(results, bindings), context)
        }
        // A turn of an earlier format, or at rest, is saved as it stands before the first call that runs.
        suspend fun beforeCall() {
            if (!turn.untouched) return
            keepRecordedEnds(turn, calls, step, results.keys)
            turn.touch { checkpoint(results, bindings).withUnasked(unasked) }
        }
        // A read has no start the store could refuse, so a request to stop is looked for before each one.
        suspend fun plain(index: Int): ToolResult {
            beforeCall()
            turn.durable.requireNoStop()
            return runPlain(turn.durable, calls[index], context, step, index, visible, emit)
        }
        // A middleware that answers a refused start itself does not take the turn past the request to stop.
        fun ended(index: Int, result: ToolResult) {
            results[index] = result
            if (turn.durable.stopping != null) throw turn.durable.stopRefusal()
        }
        fun runsPlain(call: ToolCall): Boolean {
            val tool = toolsByName[call.name]
            return tool == null || call.argumentsError != null || !tool.writes
        }
        fun asksPerson(index: Int): Boolean =
            index !in unasked && !runsPlain(calls[index]) && toolsByName[calls[index].name]?.approval != null
        if (calls.indices.any(::asksPerson)) {
            if (!resumedStep) turn.durable.requireNoStop()
            val pending = sortedMapOf<Int, PendingApproval>()
            for ((index, call) in calls.withIndex()) {
                if (index in results) continue
                val tool = toolsByName[call.name]?.takeUnless { runsPlain(call) }
                when {
                    tool == null -> ended(index, plain(index))
                    asksPerson(index) -> when (
                        val probed = approvalCall(
                            turn, tool, call, context, visible, step, index, null, bindings[index], settling = true, overLimit[index],
                        )
                    ) {
                        is LoopApproval.Waiting -> {
                            bindings[index] = probed.approval.binding
                            pending[index] = pendingApproval(
                                probed.approval.approvalId, call.id, call.name, call.arguments, probed.approval.binding,
                                probed.approval.expiresAt,
                            ).withReference(turn.durable.store.approvalReference(turn.durable.runId, probed.approval.approvalId))
                        }
                        is LoopApproval.Ready -> bindings[index] = probed.binding
                        is LoopApproval.Done -> {
                            results[index] = probed.result.withToolCallId(call.id)
                            if (!probed.readBack) unannounced += index
                            noteRefused(call, CallPosition(step, index), probed)
                        }
                    }
                    else -> Unit
                }
            }
            if (pending.isNotEmpty()) {
                keepRecordedEnds(turn, calls, step, results.keys)
                val paused = checkpoint(results, bindings).withUnasked(unasked)
                val explained = explained(turn, paused, pending)
                if (!turn.stillWaitsAs(paused)) turn.save(paused, RunStatus.Waiting)
                for (index in unannounced) announce(calls[index], results.getValue(index), emit)
                turn.paused = explained
                return null
            }
        }
        val ordered = ArrayList<ToolResult>(calls.size)
        for ((index, call) in calls.withIndex()) {
            val earlier = results[index]
            if (earlier != null) {
                if (index in unannounced) announce(call, earlier, emit)
                ordered += earlier
                continue
            }
            beforeCall()
            val runId = turn.durable.runId
            val tool = toolsByName[call.name]
            val result = when {
                runsPlain(call) -> plain(index)
                asksPerson(index) -> when (
                    val done = approvalCall(
                        turn, tool!!, call, context, visible, step, index, emit, bindings[index], settling = false, overLimit[index],
                    )
                ) {
                    is LoopApproval.Done -> done.result.withToolCallId(call.id).also { noteRefused(call, CallPosition(step, index), done) }
                    is LoopApproval.Waiting, is LoopApproval.Ready ->
                        throw IllegalStateException("Once a step's writes run, an approval call neither waits nor stays ready.")
                }
                else -> {
                    val written = turnStep(step, index)
                    val recorded = ungated.recordedWrite(turn.durable, call, written, null) { atHandler, atEnd ->
                        pipeline.execute(
                            ToolInvocation.loop(
                                call, context, operationIdFor(runId, step, index), CallPosition(step, index), failures, visible, emit,
                                ToolDispatch.Recorded(unasked = index in unasked, atHandler, atEnd),
                                recordedAs = written,
                            ),
                        )
                    }
                    recorded.withToolCallId(call.id)
                }
            }
            ended(index, result)
            ordered += result
        }
        keepRecordedEnds(turn, calls, step, calls.indices)
        return ordered
    }

    /** Finishes the child run that [turn], which was asked to stop at [at], left open there, when there is one. */
    suspend fun closeChild(turn: TurnSession, at: TurnCheckpoint) {
        (at as? TurnCheckpoint.Tools)?.link?.let { childCalls?.giveUp(turn, it, recordCode(turn.durable.stopRefusal())) }
    }

    /**
     * Notes that the approval runtime refused [call], as its step now says: the turn keeps that once the step is over, and a
     * run that fails before then still tells it.
     */
    private suspend fun noteRefused(call: ToolCall, at: CallPosition, done: LoopApproval.Done) {
        val calls = (currentCoroutineContext()[KaitRun] as? LoopRun)?.calls ?: return
        if (done.readBack || calls[at] != null) return
        calls.noted(
            SettledCall(
                at, call.id, call.name, writes = true, done.result.outcome, HandlerEnd.NotCalled, StoredEnd.Stored, AnsweredBy.Nobody,
                end = ToolEnd(done.result.withToolCallId(call.id)),
            ),
        )
    }

    /**
     * Keeps for the turn how those of the [calls] of model step [step] ended that are [answered] but were not told here: as
     * their steps say. A read that an earlier format's turn answered before it stopped has none and stays unkept.
     */
    private suspend fun keepRecordedEnds(turn: TurnSession, calls: List<ToolCall>, step: Int, answered: Iterable<Int>) {
        val ends = (currentCoroutineContext()[KaitRun] as? LoopRun)?.calls ?: return
        val unkept = answered.filter { ends[CallPosition(step, it)] == null }
        if (unkept.isEmpty()) return
        val stored = turn.durable.mutex.withLock { turn.durable.loadOrCreate() }
        for (index in unkept) {
            val call = calls[index]
            stored.settledCall(CallPosition(step, index), call, pipeline.toolNamed(call.name)?.writes ?: true)?.let(ends::settled)
        }
    }

    /** The [pending] approvals of the step paused as [at], in call order, each with the reason its tool's rule gives. */
    private suspend fun explained(turn: TurnSession, at: TurnCheckpoint.Tools, pending: Map<Int, PendingApproval>): List<PendingApproval> {
        if (pending.keys.none { counts(at.calls[it]) || it in at.overLimit }) return pending.values.toList()
        val earlier = earlierCalls(turn, at)
        return pending.map { (index, approval) ->
            currentCoroutineContext().ensureActive()
            val tool = toolsByName[at.calls[index].name]
            approval.withBecause(approvalReason(turn.durable.runId, tool, at, index, earlier.before(index), reasonOf))
        }
    }

    /** Sends the start and end of a call whose result was settled without running it in this pass, when streamed. */
    private suspend fun announce(call: ToolCall, result: ToolResult, emit: (suspend (AgentEvent) -> Unit)?) {
        if (emit == null) return
        emit(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit(AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome))
    }

    /**
     * Runs [call], number [index] of model step [step] of the turn [state] is of, without recording a start; [edit] is the
     * approval that changed it. The end of a read is recorded in the call's step only where its message would lose some of it.
     */
    private suspend fun runPlain(
        state: DurableRunState,
        call: ToolCall,
        context: C,
        step: Int,
        index: Int,
        visible: Set<String>?,
        emit: (suspend (AgentEvent) -> Unit)?,
        edit: ApprovalRecord? = null,
    ): ToolResult = pipeline.execute(
        ToolInvocation.loop(
            call, context, operationIdFor(state.runId, step, index), CallPosition(step, index), failures, visible, emit,
            ToolDispatch.Direct { end ->
                val payload = toolStepPayload(end, tool = call.name)
                recordKnownEnd {
                    state.mutex.withLock {
                        state.recordRead(turnStep(step, index), payload, completed = end.result.outcome == ToolCallOutcome.Completed)
                    }
                }
            },
            edit,
        ),
    )

    /**
     * One call of a turn to a tool that needs a person, through the approval runtime. A call whose step has a record is
     * told by it, whatever the tool's own check or binding would say now. While [settling] the step, it runs nothing: an
     * approval that permits the call leaves it ready, and a binding that differs from the [settled] one refuses the
     * step. Once the step's writes run, it never asks for an approval: a call without one that permits it now, its
     * binding changed since it was settled included, gets a refusal as its result. An approval of a call that is
     * [overLimit] lets it go over those limits, which the person who gave it was told of.
     */
    private suspend fun approvalCall(
        turn: TurnSession,
        tool: Tool,
        call: ToolCall,
        context: C,
        visible: Set<String>?,
        step: Int,
        index: Int,
        emit: (suspend (AgentEvent) -> Unit)?,
        settled: ApprovalBinding?,
        settling: Boolean,
        overLimit: OverLimit?,
    ): LoopApproval {
        val runId = turn.durable.runId
        val operationId = operationIdFor(runId, step, index)
        val declared = tool.approval ?: throw IllegalStateException("Only a tool that needs a person makes an approval call.")
        ungated.recorded(turn.durable, call, turnStep(step, index), settled)?.let { return it }
        // Refused by the tool's own check: the gate answers it, and no approval is asked for.
        val requested = bindingOf(runId, tool, call, context, step, index)
            ?: return LoopApproval.Done(runPlain(turn.durable, call, context, step, index, visible, emit))
        // An approver who changed the arguments approved that call instead: it runs, and is gated, with them.
        val edit = turn.durable.store.loadRun(runId)?.approvals
            ?.lastOrNull { it.binding.step == requested.step }
            ?.takeIf { it.binding == requested && it.state == ApprovalState.Approved && it.editedArguments != null && declared.editable }
        val runs = edit?.editedArguments?.let(call::withArguments) ?: call
        val binding = if (edit == null) {
            requested
        } else {
            bindingOf(runId, tool, runs, context, step, index)
                ?: return LoopApproval.Done(runPlain(turn.durable, runs, context, step, index, visible, emit, edit))
        }
        val calls = ApprovalCalls(declared.lease ?: approvalLease(runTimeout), overLimit?.limits.orEmpty()) { gatedCall, gatedStep, beforeRun ->
            pipeline.execute(
                ToolInvocation.loop(
                    gatedCall, context, operationId, CallPosition(step, index), failures, visible, emit, ToolDispatch.Approval(beforeRun),
                    edit, gatedStep,
                ),
            )
        }
        return try {
            calls.inLoop(
                turn.durable, runs, requested.step, binding, requested, declared.editable, settled,
                { turn.durable.store.now().plusMillis(declared.expiresIn.inWholeMilliseconds) },
                { approval, by -> declared.accepts(approval, by) },
                declared.lease, settling, turn.rejections,
            )
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.ApprovalExpired) throw e
            LoopApproval.Done(calls.expired(turn.durable, requested.step, tool.name, call.id, e.approvalId))
        }
    }
}

/**
 * The binding an approval of [call], call [index] of model step [step] of run [runId], needs now: the run, the
 * call's step, the tool, its arguments and what the tool derives from them. Null when the tool's own check refuses
 * the call, so that no approval is asked for it.
 */
internal suspend fun <C> bindingOf(runId: String, tool: Tool, call: ToolCall, context: C, step: Int, index: Int): ApprovalBinding? {
    val admission = tool.admit(call.arguments, context) as? ToolAdmission.NeedsApproval ?: return null
    return ApprovalBinding(
        runId, StepKey(turnStepId(step, index), 0), tool.name, canonicalArgumentsHash(call.arguments),
        admission.principal, admission.tenant, admission.domainVersion,
    )
}
