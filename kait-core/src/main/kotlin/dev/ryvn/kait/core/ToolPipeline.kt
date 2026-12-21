@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteCallRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Runs one tool call of an agent from the model's request to its result: the checks before the gate, the gate, the
 * `wrapToolCall` middleware around the single handler, the handler's attempts, and the call's one terminal event.
 * Holds only what the agent fixed at creation; everything about one call lives in its [ToolInvocation].
 */
internal class ToolPipeline<C>(
    spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
    approve: suspend (ToolAdmission.NeedsApproval, ApprovalRecord, Instant) -> ToolAdmission,
) {
    private val toolsByName: Map<String, Tool> = spec.tools.associateBy { it.name }
    private val throwOnToolError: Boolean = spec.throwOnToolError
    private val toolErrorText: (String, Throwable) -> String = spec.toolErrorText
    private val onToolError: ((String, Throwable) -> Unit)? = spec.onToolError
    private val toolGate = ToolGate(spec.restrictions, approve)

    /** Reports a tool call whose failure the model reads: the hook, or else one WARN line unless [logged] already. */
    private fun reportToolFailure(runId: String, tool: String, error: Throwable, logged: Boolean) {
        val hook = onToolError
        if (hook != null) hook(tool, error) else if (!logged) logToolFailure(runId, tool, error)
    }

    suspend fun execute(invocation: ToolInvocation<C>): ToolResult {
        val call = invocation.call
        val context = invocation.context
        val emit = invocation.emit
        val visibleTools = invocation.visible
        val operationId = invocation.operationId
        val throwErrors = invocation.throwsErrors
        val beforeRun = invocation.beforeRun
        val edit = invocation.edit
        val recordInterrupted = invocation.recordsInterruptedWrite
        val refuseUndeclaredWrite = invocation.refusesUndeclaredWrite
        val fromTruncatedReply = invocation.fromTruncatedReply
        val onHandler = invocation.onHandler
        if (call.argumentsError != null) {
            return toolError(
                call,
                "Arguments for tool '${call.name}' were not valid JSON " +
                    "(${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema.",
                emit,
                throwErrors,
            )
        }
        val tool = toolsByName[call.name]
            ?: return toolError(call, "Unknown tool '${call.name}'.", emit, throwErrors)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        val operation = ToolOperation()
        val refusal = when {
            fromTruncatedReply ->
                "the model reply that made this call was truncated (finishReason=LENGTH), so its arguments may be " +
                    "incomplete; ask the model again"
            visibleTools != null && call.name !in visibleTools ->
                "tool '${call.name}' was not offered in the model request at this step"
            else -> null
        }
        if (refusal != null) {
            val denial = ToolDeniedException(call.name, refusal)
            for (mw in middleware) {
                mw.onToolRejected(ToolCallRequest(call, tool).withOperationId(operationId), denial, context)
            }
            val rejected = finishTool(
                call, emit,
                ToolResult(call.id, GateDenial(denial).text, isError = true)
                    .withOutcome(operation.end(OperationEvent.Refused)),
            )
            if (throwErrors) throw denial
            return rejected
        }

        var approved: GateApproval? = null
        var atHandler: (suspend () -> LeaseDeadline)? = null
        var held: HeldApproval? = null
        var notice: String? = null
        val handlerClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val handlerEntered = java.util.concurrent.atomic.AtomicBoolean(false)
        val executed = java.util.concurrent.atomic.AtomicReference<ToolCallOutcome?>(null)
        var handler: suspend (ToolCallRequest) -> ToolResult = { req ->
            if (handlerClosed.get()) {
                throw KaitConfigurationException(
                    "KAIT-E120",
                    "wrapToolCall handler for tool '${call.name}' was called " +
                        "after the tool call finished, so the tool was not " +
                        "executed. Call handler during wrapToolCall, not later.",
                )
            }
            fun beforeGate() = KaitConfigurationException(
                "KAIT-E120",
                "wrapToolCall handler for tool '${call.name}' was called " +
                    "before the policy gate approved it, so the tool was not " +
                    "executed. Call handler during wrapToolCall, not later.",
            )
            fun moreThanOnce() = KaitConfigurationException(
                "KAIT-E120",
                "wrapToolCall called its handler more than once for tool " +
                    "'${call.name}', so the tool was not executed again. " +
                    "Call handler once; declare retries with the tool retry policy.",
            )
            val state = operation.state
            if (state == OperationState.Proposed || state == OperationState.AwaitingApproval) throw beforeGate()
            if (state != OperationState.Authorized || !handlerEntered.compareAndSet(false, true)) throw moreThanOnce()
            val approval = approved ?: throw beforeGate()
            val gate = approval.request
            if (req != gate) {
                throw KaitConfigurationException(
                    "KAIT-E119",
                    "Tool '${call.name}' was changed after the policy gate " +
                        "approved it, so it was not executed. Rewrite tool " +
                        "arguments in afterModel, before the gate runs.",
                )
            }
            // A tool that needs a person's approval is admitted only with the approval in hand, checked at the store's
            // time once; the retries of that one start are admitted at the same instant, so expiry never cuts them off.
            val heldAt = held?.let { given -> given.now().let { at -> HeldApproval(given.approval) { at } } }
            val admitted = when (val given = toolGate.admitWith(approval.admission, heldAt, call.name)) {
                is ToolAdmission.Admitted -> given
                is ToolAdmission.Denied -> throw given.error
                is ToolAdmission.NeedsApproval -> throw approvalNeededError(call.name, "this call")
            }
            // An approval call records that it is executing here, after every middleware, so a middleware answer or a
            // throw before this point leaves the approval unused and no step started.
            val lease = atHandler?.invoke() ?: onHandler?.invoke(gate)
            if (!operation.startHandler()) throw moreThanOnce()
            if (tool.writes) currentCoroutineContext()[WriteCallRecorder]?.record(call.name, gate.idempotencyKey)
            var retriesLogged = false
            val produced = try {
                ToolResult(
                    call.id,
                    withinLease(lease, gate) {
                        executeWithRetry(
                            gate, admitted,
                            readmit = { toolGate.admitWith(tool.admit(admitted.arguments, context), heldAt, call.name) },
                            restrict = { toolGate.restrictionDenial(gate, context) },
                            exhausted = { retriesLogged = true },
                        )
                    },
                )
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (tool.writes) {
                    val unknown = UnknownToolOutcomeException(
                        call.name, gate.idempotencyKey, cause = e,
                    )
                    if (throwErrors) throw unknown
                    reportToolFailure(gate.runId, call.name, unknown, retriesLogged)
                    ToolResult(call.id, "Error: ${unknown.message}", isError = true)
                        .withOutcome(ToolCallOutcome.Unknown)
                } else if (e is TimeoutCancellationException) {
                    if (throwErrors) {
                        throw ToolException(
                            call.name,
                            "Tool '${call.name}' timed out inside the tool or a wrapToolCall middleware, " +
                                "not at the run timeout or toolTimeoutMiddleware: ${e.message}",
                            e,
                        )
                    }
                    reportToolFailure(gate.runId, call.name, e, retriesLogged)
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' timed out (${e.message}). Retry with a narrower request.",
                        isError = true,
                    )
                } else {
                    if (throwErrors) {
                        throw ToolException(
                            call.name,
                            "Tool '${call.name}' was cancelled while its run was still active: ${e.message}",
                            e,
                        )
                    }
                    reportToolFailure(gate.runId, call.name, e, retriesLogged)
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' was cancelled while its run was still active (${e.message}).",
                        isError = true,
                    )
                }
            } catch (e: UnknownToolOutcomeException) {
                if (throwErrors) throw e
                reportToolFailure(gate.runId, call.name, e, retriesLogged)
                ToolResult(call.id, "Error: ${e.message}", isError = true)
                    .withOutcome(ToolCallOutcome.Unknown)
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: ToolDeniedException) {
                if (throwErrors) throw e
                ToolResult(call.id, "Error: tool call denied: ${e.reason}", isError = true)
                    .withOutcome(ToolCallOutcome.Rejected)
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (throwErrors) {
                    throw if (e is ToolException) e
                    else ToolException(call.name, "Tool '${call.name}' failed: ${e.message}", e)
                }
                reportToolFailure(gate.runId, call.name, e, retriesLogged)
                ToolResult(call.id, toolErrorText(call.name, e), isError = true)
            }
            executed.set(produced.outcome)
            produced
        }
        val innermost = handler
        handler = { req ->
            try {
                innermost(req)
            } catch (e: Throwable) {
                if (operation.state == OperationState.Executing && executed.get() == null) {
                    executed.set(handlerThrewOutcome(e, tool.writes))
                }
                throw e
            }
        }
        for (mw in middleware.asReversed()) {
            val next = handler
            handler = { req -> settleToolResult(mw.wrapToolCall(req, context, next), executed.get(), tool.writes) }
        }
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
        val request = ToolCallRequest(call, tool).withRunId(runId).withOperationId(operationId)
        val result = try {
            val approval = when (val gate = toolGate.enforcePolicyGate(request, tool, context)) {
                is GateDenial -> {
                    for (mw in middleware) mw.onToolRejected(request, gate.exception, context)
                    val denied = operation.end(OperationEvent.GateDenied)
                    if (throwErrors) throw gate.exception
                    val text = edit?.let { editRefusedNotice(it) + gate.text } ?: gate.text
                    return finishTool(call, emit, ToolResult(call.id, text, isError = true).withOutcome(denied))
                }
                is GateApproval -> gate
            }
            if (approval.admission is ToolAdmission.NeedsApproval && beforeRun == null) {
                throw approvalNeededError(call.name, "a call that cannot pause, such as a run scope's tool port,")
            }
            operation.on(if (beforeRun == null) OperationEvent.GateAllowed else OperationEvent.ApprovalNeeded)
            if (refuseUndeclaredWrite && tool.writes && approval.request.declaredIdempotencyKey == null) {
                throw undeclaredWriteKey(call.name, operationId)
            }
            if (beforeRun != null) {
                val decided = beforeRun(approval.request)
                decided.event?.let(operation::on)
                decided.result?.let { return finishTool(call, emit, it) }
                atHandler = decided.atHandler
                held = decided.held
                notice = decided.notice
            }
            approved = approval
            val returned = try {
                settleToolResult(handler(approval.request), executed.get(), tool.writes).withToolCallId(call.id)
                    .let { result -> notice?.takeIf { handlerEntered.get() }?.let { result.withText(it + result.text) } ?: result }
            } finally {
                handlerClosed.set(true)
            }
            operation.settle(returned.outcome)
            returned
        } catch (e: Throwable) {
            val state = operation.state
            val handlerCalled = state == OperationState.Executing
            var outcome = thrownOutcome(e, tool.writes, executed.get(), handlerCalled)
            if (!state.terminal) {
                try {
                    operation.on(thrownEvent(state, e, outcome))
                } catch (illegal: IllegalStateException) {
                    e.addSuppressed(illegal)
                }
            }
            // An approval that expired before the call ran ends it Rejected, with the text its turn records.
            val expired = operation.state == OperationState.Expired && e is ExecutionConflictException
            if (expired) outcome = outcomeOf(operation.state) ?: outcome
            withContext(NonCancellable) {
                emit?.invoke(
                    AgentEvent.ToolFinished(
                        call.id, call.name,
                        if (expired) approvalExpiredText((e as ExecutionConflictException).approvalId) else "Error: ${e.message ?: e::class.simpleName}",
                        isError = true, outcome = outcome,
                    ),
                )
            }
            val started = approved
            if (tool.writes && outcome == ToolCallOutcome.Unknown && handlerCalled) {
                currentCoroutineContext()[DurableStepElement]?.noteUnknownWrite(
                    call.name, started?.request?.idempotencyKey ?: request.idempotencyKey,
                )
            }
            if (recordInterrupted && e is CancellationException && tool.writes && started != null) {
                val unknown = UnknownToolOutcomeException(call.name, started.request.idempotencyKey, cause = e)
                currentCoroutineContext()[InterruptedWriteRecorder]?.record(
                    call,
                    ToolResult(call.id, "Error: ${unknown.message}", isError = true)
                        .withOutcome(ToolCallOutcome.Unknown),
                    e,
                )
            }
            throw e
        }
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, result.text, result.isError, result.outcome,
            ),
        )
        if (tool.writes && result.outcome == ToolCallOutcome.Unknown) {
            currentCoroutineContext()[DurableStepElement]?.noteUnknownWrite(
                call.name, approved?.request?.idempotencyKey ?: request.idempotencyKey,
            )
        }
        return result
    }

    /**
     * Applied to what every `wrapToolCall` layer returns, so an outer middleware, such as a listener, sees it too.
     * The runtime owns the outcome of a call that ran: [returned] keeps the text `wrapToolCall` middleware gave it,
     * but an [executed] `Unknown` stays `Unknown`, and a write keeps the outcome it [executed] with, its error flag
     * following it. A read's flag and outcome are middleware's to change; a call that never ran keeps [returned].
     */
    private fun settleToolResult(returned: ToolResult, executed: ToolCallOutcome?, writes: Boolean): ToolResult = when {
        executed == null -> returned
        executed == ToolCallOutcome.Unknown -> returned.withIsError(true).withOutcome(ToolCallOutcome.Unknown)
        writes -> returned.withIsError(executed != ToolCallOutcome.Completed).withOutcome(executed)
        else -> returned
    }

    private suspend fun finishTool(
        call: ToolCall,
        emit: (suspend (AgentEvent) -> Unit)?,
        result: ToolResult,
    ): ToolResult {
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, result.text, result.isError, result.outcome,
            ),
        )
        return result
    }

    suspend fun toolError(
        call: ToolCall,
        message: String,
        emit: (suspend (AgentEvent) -> Unit)?,
        throwErrors: Boolean = throwOnToolError,
    ): ToolResult {
        val refused = ToolOperation().end(OperationEvent.Refused)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, message, isError = true,
                outcome = refused,
            ),
        )
        if (throwErrors) throw ToolException(call.name, message)
        return ToolResult(call.id, "Error: $message", isError = true)
            .withOutcome(refused)
    }
}

private fun undeclaredWriteKey(toolName: String, operationId: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E218",
        "Write tool '$toolName' declares repeat = WriteRepeat.NewWrite and was called through the tool port " +
            "of a run scope with an execution store, outside durableStep, so it was not executed: its key would be " +
            "the operation id '$operationId', and a resumed run can name a different write at that step and index, " +
            "which a system that deduplicates on the key would answer with the earlier write's result. To fix it, " +
            "pass idempotencyKey = { input, context -> ... } returning a stable key derived from the call, or call " +
            "the write inside durableStep, whose record keeps it from running again.",
    )

