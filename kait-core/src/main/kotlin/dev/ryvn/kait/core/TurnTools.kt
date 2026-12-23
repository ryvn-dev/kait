@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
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
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.time.Duration

/**
 * The tool calls of a turn, a run that can pause for a person, run through [pipeline]: [failures] is the agent's
 * `throwOnToolError`, [runTimeout] its run timeout, from which the default approval lease follows, [pendingApproval]
 * describes an approval the turn waits for, and [needsPerson] asks a tool's `onlyWhen` about a call.
 */
internal class TurnTools<C>(
    private val pipeline: ToolPipeline<C>,
    private val toolsByName: Map<String, Tool>,
    private val failures: ToolFailureMode,
    private val runTimeout: Duration?,
    private val pendingApproval: (String, String, String, JsonObject, ApprovalBinding, Instant) -> PendingApproval,
    private val needsPerson: (ToolAdmission.NeedsApproval) -> Boolean,
    private val childCalls: ChildCalls<C>? = null,
) {
    /** Reads recorded calls back and runs the writes no person is asked about. */
    private val ungated = ApprovalCalls(approvalLease(runTimeout)) { _, _, _ ->
        throw IllegalStateException("A recorded call runs, and is read back, without the approval gate.")
    }

    /**
     * The [calls] of a new step of run [runId] that need no person though their tool has an approval: those its `allow`
     * lets through and its `onlyWhen` is false for. Asked once, before the turn keeps the step; a condition that throws
     * needs a person, and so does a call `allow` denies, which the step refuses without asking one.
     */
    suspend fun unasked(runId: String, calls: List<ToolCall>, context: C): Set<Int> {
        if (childCalls != null && calls.any { childCalls.delegates(it.name) }) return emptySet()
        return calls.indices.filterTo(mutableSetOf()) { index ->
            val call = calls[index]
            val tool = toolsByName[call.name]?.takeIf { call.argumentsError == null && it.approval?.conditional == true }
            val admission = tool?.admit(call.arguments, context) as? ToolAdmission.NeedsApproval ?: return@filterTo false
            try {
                !needsPerson(admission)
            } catch (e: Exception) {
                if (e is CancellationException && !cancelledInside(e)) throw e
                logConditionFailure(runId, call.name, e)
                false
            }
        }
    }

    /**
     * Runs the tool calls of one model step of a turn, after [known] ones, which already have a result. A call of a resumed
     * step whose step has a record is read back from it before anything is asked about it, and one that started without an
     * end stops the turn before any other call runs. A call needs a
     * person when its tool has an approval and it is not one of the [unasked] ones the turn keeps. When a call
     * needs a person, the step is settled first: its reads and unknown calls run in call order, and every call that needs
     * a person is checked against the approvals of the run, each binding compared with the one [settled] at the pause
     * (a difference refuses the step before any write); an approval is requested for each one without. While one is
     * pending no write runs and the turn pauses: [checkpoint] with the results and bindings so far is saved, the pending
     * approvals are put on [turn], and the return is null. Then the writes run in call order, and nothing pauses again:
     * an approved write runs under its approval, a rejected or expired one gets its result, one whose binding changed
     * since, as after an earlier write of the step, is refused, and every other write runs recorded, so a resumed turn
     * reads its result back. A step that calls a child agent goes to [ChildCalls], with the [link] the turn saved
     * for that call before it stopped.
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
        unasked: Set<Int>,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint.Tools,
    ): List<ToolResult>? {
        if (childCalls != null && calls.any { childCalls.delegates(it.name) }) {
            return childCalls.execute(turn, calls, context, emit, visible, step, known, link, checkpoint)
        }
        val results = known.mapValues { (index, result) -> result.withToolCallId(calls[index].id) }.toMutableMap()
        val bindings = settled.toMutableMap()
        val unannounced = mutableSetOf<Int>()
        if ((turn.restored as? TurnCheckpoint.Tools)?.progress?.step == step) {
            for ((index, call) in calls.withIndex()) {
                if (index in results) continue
                val recorded = ungated.recorded(turn.durable, call, turnStep(step, index), settled[index]) ?: continue
                results[index] = recorded.result.withToolCallId(call.id)
            }
        }
        fun runsPlain(call: ToolCall): Boolean {
            val tool = toolsByName[call.name]
            return tool == null || call.argumentsError != null || !tool.writes
        }
        fun asksPerson(index: Int): Boolean =
            index !in unasked && !runsPlain(calls[index]) && toolsByName[calls[index].name]?.approval != null
        if (calls.indices.any(::asksPerson)) {
            val pending = mutableListOf<PendingApproval>()
            for ((index, call) in calls.withIndex()) {
                if (index in results) continue
                val tool = toolsByName[call.name]?.takeUnless { runsPlain(call) }
                when {
                    tool == null -> results[index] = pipeline.execute(
                        ToolInvocation.loop(call, context, operationIdFor(turn.durable.runId, step, index), failures, visible, emit),
                    )
                    asksPerson(index) -> when (
                        val probed = approvalCall(turn, tool, call, context, visible, step, index, null, bindings[index], settling = true)
                    ) {
                        is LoopApproval.Waiting -> {
                            bindings[index] = probed.approval.binding
                            pending += pendingApproval(
                                probed.approval.approvalId, call.id, call.name, call.arguments, probed.approval.binding,
                                probed.approval.expiresAt,
                            ).withReference(turn.durable.store.approvalReference(turn.durable.runId, probed.approval.approvalId))
                        }
                        is LoopApproval.Ready -> bindings[index] = probed.binding
                        is LoopApproval.Done -> {
                            results[index] = probed.result.withToolCallId(call.id)
                            if (!probed.readBack) unannounced += index
                        }
                    }
                    else -> Unit
                }
            }
            if (pending.isNotEmpty()) {
                turn.save(checkpoint(results, bindings), RunStatus.Waiting)
                for (index in unannounced) announce(calls[index], results.getValue(index), emit)
                turn.paused = pending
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
            val runId = turn.durable.runId
            val tool = toolsByName[call.name]
            ordered += when {
                runsPlain(call) -> pipeline.execute(ToolInvocation.loop(call, context, operationIdFor(runId, step, index), failures, visible, emit))
                asksPerson(index) -> when (
                    val done = approvalCall(turn, tool!!, call, context, visible, step, index, emit, bindings[index], settling = false)
                ) {
                    is LoopApproval.Done -> done.result.withToolCallId(call.id)
                    is LoopApproval.Waiting, is LoopApproval.Ready ->
                        throw IllegalStateException("Once a step's writes run, an approval call neither waits nor stays ready.")
                }
                else -> {
                    val written = turnStep(step, index)
                    val recorded = ungated.recordedWrite(turn.durable, call, written, null) { atHandler, atEnd ->
                        pipeline.execute(
                            ToolInvocation.loop(
                                call, context, operationIdFor(runId, step, index), failures, visible, emit,
                                ToolDispatch.Recorded(unasked = index in unasked, atHandler, atEnd),
                                recordedAs = written,
                            ),
                        )
                    }
                    recorded.withToolCallId(call.id)
                }
            }
        }
        return ordered
    }

    /** Sends the start and end of a call whose result was settled without running it in this pass, when streamed. */
    private suspend fun announce(call: ToolCall, result: ToolResult, emit: (suspend (AgentEvent) -> Unit)?) {
        if (emit == null) return
        emit(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit(AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome))
    }

    /**
     * One call of a turn to a tool that needs a person, through the approval runtime. A call whose step has a record is
     * told by it, whatever the tool's own check or binding would say now. While [settling] the step, it runs nothing: an
     * approval that permits the call leaves it ready, and a binding that differs from the [settled] one refuses the
     * step. Once the step's writes run, it never asks for an approval: a call without one that permits it now, its
     * binding changed since it was settled included, gets a refusal as its result.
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
    ): LoopApproval {
        val runId = turn.durable.runId
        val operationId = operationIdFor(runId, step, index)
        val declared = tool.approval ?: throw IllegalStateException("Only a tool that needs a person makes an approval call.")
        ungated.recorded(turn.durable, call, turnStep(step, index), settled)?.let { return it }
        // Refused by the tool's own check: the gate answers it, and no approval is asked for.
        val requested = bindingOf(runId, tool, call, context, step, index)
            ?: return LoopApproval.Done(pipeline.execute(ToolInvocation.loop(call, context, operationId, failures, visible, emit)))
        // An approver who changed the arguments approved that call instead: it runs, and is gated, with them.
        val edit = turn.durable.store.loadRun(runId)?.approvals
            ?.lastOrNull { it.binding.step == requested.step }
            ?.takeIf { it.binding == requested && it.state == ApprovalState.Approved && it.editedArguments != null && declared.editable }
        val runs = edit?.editedArguments?.let(call::withArguments) ?: call
        val binding = if (edit == null) {
            requested
        } else {
            bindingOf(runId, tool, runs, context, step, index)
                ?: return LoopApproval.Done(pipeline.execute(ToolInvocation.loop(runs, context, operationId, failures, visible, emit, edit = edit)))
        }
        val calls = ApprovalCalls(declared.lease ?: approvalLease(runTimeout)) { gatedCall, gatedStep, beforeRun ->
            pipeline.execute(
                ToolInvocation.loop(
                    gatedCall, context, operationId, failures, visible, emit, ToolDispatch.Approval(beforeRun), edit, gatedStep,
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
            LoopApproval.Done(
                ToolResult(call.id, approvalExpiredText(e.approvalId), isError = true).withOutcome(ToolCallOutcome.Rejected),
            )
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
