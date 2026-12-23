@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentSpec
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
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteCallRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs one tool call of an agent from the model's request to its result: the checks before the gate, the gate, the
 * `wrapToolCall` middleware around the single handler, the handler's attempts, and the call's one terminal event.
 * Holds only what the agent fixed at creation; everything about one call lives in its [ToolInvocation] and its frame.
 */
internal class ToolPipeline<C>(
    spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
    approvals: ApprovalAdmission,
) {
    private val toolsByName: Map<String, Tool> = spec.tools.associateBy { it.name }
    private val throwOnToolError: Boolean = spec.throwOnToolError
    private val toolErrorText: (String, Throwable) -> String = spec.toolErrorText
    private val onToolError: ((String, Throwable) -> Unit)? = spec.onToolError
    private val toolCallTimeout: Duration? = spec.toolCallTimeout
    private val toolGate = ToolGate(spec.restrictions, approvals)

    /**
     * One call of [tool] past its first checks: what the gate and the approval runtime settle, read when its handler
     * runs, [trace], the call's events in its run's record when the run keeps one, and the [context] its middleware
     * gives back to its handler.
     */
    private class CallFrame<C>(val input: ToolInvocation<C>, val tool: Tool, val trace: ToolTrace?, val context: CallContext) {
        val operation = ToolOperation()
        var approved: GateApproval? = null
        var atHandler: (suspend (StepStart) -> LeaseDeadline)? = null
        var held: HeldApproval? = null
        var notice: String? = null
        val handlerEntered = AtomicBoolean(false)

        /** Decided once: true where the handler starts, false where the middleware that called it ended first, so it never does. */
        val starts = AtomicReference<Boolean?>(null)

        /** How the handler ended, decided once; null while it has not, and for a read that a fatal error ended. */
        val executed = AtomicReference<ToolCallOutcome?>(null)

        /** What the handler returned, with the text the middleware that returned since gave it; null until it returned. */
        @Volatile
        var returned: ToolResult? = null

        /** Gives what the model reads for a handler that failed or was denied, also when the call throws instead. */
        @Volatile
        var failed: (() -> ToolResult)? = null
        var atEnd: (suspend (ToolResult) -> Unit)? = null

        /** Records the end of a call that has a step of its own in that step; null for any other call. */
        val stepEnd: (suspend (ToolResult) -> Unit)? get() = atEnd ?: input.onEnd

        /** Whether the start of the call's handler was recorded in a step of its own, as an approved read's is too. */
        val stepStarted: Boolean get() = starts.get() == true && stepEnd != null

        /** Whether the call is a write with a step of its own, which its handler's start was recorded in. */
        val ownStep: Boolean get() = tool.writes && stepStarted

        /** Whether the end of a call whose handler was called was recorded, in its step and in the run's record. */
        @Volatile
        var endRecorded = false

        /** Whether the store did not take that end: what the write did is unknown to everyone who asks the store. */
        @Volatile
        var endLost = false

        /** Whether the end of the call, a write, is recorded once its middleware returned, so that it can still be lost. */
        val recordsEnd: Boolean get() = tool.writes && input.dispatch !is ToolDispatch.Child && (trace != null || stepEnd != null)

        /** What is told how the call ended once its end is recorded, or what failed when the store did not take it. */
        val atRecordedEnd = ConcurrentLinkedQueue<suspend (Throwable?) -> Unit>()

        /** Tells everyone of [atRecordedEnd], once each; what one of them throws is thrown before the next is told. */
        suspend fun tellEnd(lost: Throwable?) {
            while (true) (atRecordedEnd.poll() ?: return)(lost)
        }
    }

    /** One run of a middleware around the rest of its call: whether it [ended], and how many calls of its handler have not. */
    private class Layer {
        val ended = AtomicBoolean(false)
        val inside = AtomicInteger()
    }

    /** What the gate step came to: the call goes on to its handler with [Through.approval], or [Finished] with its result. */
    private sealed interface Gated {
        class Through(val approval: GateApproval) : Gated

        class Finished(val result: ToolResult) : Gated
    }

    /** Reports a tool call whose failure the model reads: the hook, or else one WARN line unless [logged] already. */
    private fun reportToolFailure(runId: String, tool: String, error: Throwable, logged: Boolean) {
        val hook = onToolError
        if (hook != null) hook(tool, error) else if (!logged) logToolFailure(runId, tool, error)
    }

    suspend fun execute(input: ToolInvocation<C>): ToolResult {
        val call = input.call
        val recorder = (currentCoroutineContext()[KaitRun] as? LoopRun)?.recorder
        val known = toolsByName[call.name]
        if (call.argumentsError != null || known == null) {
            recorder?.let { ToolTrace(it, input.recordSource, write = known?.writes == true).refused() }
        }
        if (call.argumentsError != null) {
            return toolError(
                call,
                "Arguments for tool '${call.name}' were not valid JSON " +
                    "(${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema.",
                input.emit,
                input.throwsErrors,
            )
        }
        val tool = known
            ?: return toolError(call, unknownTool(call.name, input.visible?.filter { it in toolsByName }), input.emit, input.throwsErrors)
        input.emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        val delegation = input.dispatch as? ToolDispatch.Child
        val trace = when {
            recorder == null || delegation?.resumed == true -> null
            // The call is shown as no write of this run: what the child writes, and whether it may be lost, is in the child's record.
            delegation != null -> ToolTrace(recorder, input.recordSource, write = false, delegation.ids)
            input.recordedAs != null -> ToolTrace(recorder, input.recordSource, tool.writes, ownStep = true)
            else -> ToolTrace(
                recorder, input.recordSource, tool.writes,
                within = currentCoroutineContext()[DurableStepElement]?.takeIf { it.state.recorder === recorder }?.step,
            )
        }
        trace?.proposed()
        val frame = CallFrame(input, tool, trace, CallContext(currentCoroutineContext()))
        validate(frame)?.let { return it }
        val handler = wrap(frame)
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
        val request = ToolCallRequest(call, tool).withRunId(runId).withOperationId(input.operationId)
        val result = try {
            when (val gated = gate(frame, request)) {
                is Gated.Finished -> {
                    trace?.moved(frame.operation)
                    return gated.result
                }
                is Gated.Through -> {
                    trace?.moved(frame.operation)
                    dispatch(frame, handler, gated.approval)
                }
            }
        } catch (e: Throwable) {
            settleThrown(frame, request, callFailure(frame, request, e))
        }
        return settle(frame, request, result)
    }

    /** Refuses a call from a truncated reply or to a tool its model request did not offer; null when it may go on. */
    private suspend fun validate(frame: CallFrame<C>): ToolResult? {
        val input = frame.input
        val call = input.call
        val visibleTools = input.visible
        val refusal = when {
            input.fromTruncatedReply ->
                "the model reply that made this call was truncated (finishReason=LENGTH), so its arguments may be " +
                    "incomplete; ask the model again"
            visibleTools != null && call.name !in visibleTools ->
                "tool '${call.name}' was not offered in the model request at this step"
            else -> null
        } ?: return null
        val denial = ToolDeniedException(call.name, refusal)
        for (mw in middleware) {
            mw.onToolRejected(ToolCallRequest(call, frame.tool).withOperationId(input.operationId), denial, input.context)
        }
        val refused = frame.operation.end(OperationEvent.Refused)
        frame.trace?.moved(frame.operation)
        val rejected = finishTool(call, input.emit, ToolResult(call.id, GateDenial(denial).text, isError = true).withOutcome(refused))
        if (input.throwsErrors) throw denial
        return rejected
    }

    /** The handler the first `wrapToolCall` middleware gets: [handle] innermost, each middleware around the ones after it. */
    private fun wrap(frame: CallFrame<C>): suspend (ToolCallRequest) -> ToolResult {
        val tool = frame.tool
        var handler: suspend (ToolCallRequest) -> ToolResult = { req ->
            try {
                handle(frame, req)
            } catch (e: Throwable) {
                if (frame.operation.state == OperationState.Executing) {
                    frame.executed.compareAndSet(null, handlerThrewOutcome(e, tool.writes))
                }
                noteThrown(frame, req, e)
                throw e
            }
        }
        for (mw in middleware.asReversed()) {
            val next = handler
            handler = { req ->
                val layer = Layer()
                val returned = try {
                    mw.wrapToolCall(req, frame.input.context) { inner ->
                        layer.inside.incrementAndGet()
                        try {
                            if (layer.ended.get()) throw calledLate(tool.name)
                            frame.context.run { next(inner) }
                        } finally {
                            layer.inside.decrementAndGet()
                        }
                    }
                } catch (e: Throwable) {
                    val unknown = leftRunning(frame, layer, e)
                    val thrown = unknown?.takeUnless { isFatal(e) || (e is CancellationException && !cancelledInside(e)) } ?: e
                    noteThrown(frame, req, thrown)
                    throw thrown
                }
                val unknown = leftRunning(frame, layer, cause = null)?.takeIf { returned.outcome != ToolCallOutcome.Unknown }
                settleToolResult(unknown?.let { returned.withText("Error: ${it.message}") } ?: returned, frame.executed.get(), tool.writes)
                    .also { if (frame.executed.get() != null) frame.returned = it }
            }
        }
        return handler
    }

    /**
     * Notes in the run, for a listener outside the handler or middleware that threw [e], the outcome that ToolFinished
     * will give a write whose handler was called, or a call whose start may be recorded.
     */
    private suspend fun noteThrown(frame: CallFrame<C>, request: ToolCallRequest, e: Throwable) {
        val ran = frame.executed.get()
        if (ran != ToolCallOutcome.Unknown && (!frame.tool.writes || frame.operation.state != OperationState.Executing)) return
        val outcome = thrownOutcome(callFailure(frame, request, e), frame.tool.writes, ran, handlerCalled = true, frame.ownStep)
        currentCoroutineContext()[KaitRun]?.attributes?.put(THROWN_WRITE + frame.input.operationId, outcome)
    }

    /**
     * Ends [layer], a middleware that threw [cause] or returned: the unknown outcome of a write whose handler it left
     * running, which nothing that handler does later changes; null when it left none. A handler it called that has not
     * started never starts.
     */
    private fun leftRunning(frame: CallFrame<C>, layer: Layer, cause: Throwable?): UnknownToolOutcomeException? {
        layer.ended.set(true)
        if (layer.inside.get() == 0) return null
        frame.starts.compareAndSet(null, false)
        if (!frame.tool.writes || frame.starts.get() != true || !frame.executed.compareAndSet(null, ToolCallOutcome.Unknown)) return null
        val sent = frame.approved?.request ?: return null
        return UnknownToolOutcomeException(sent.name, sent.idempotencyKey, cause = cause)
    }

    /**
     * The innermost handler: refuses a call before the gate approved it or more than once
     * (KAIT-E120) and a request changed after the gate (KAIT-E119); otherwise admits the call, starts it once and runs
     * its attempts within its lease, and turns what they ended with into the call's result.
     */
    private suspend fun handle(frame: CallFrame<C>, req: ToolCallRequest): ToolResult {
        val input = frame.input
        val call = input.call
        val tool = frame.tool
        val context = input.context
        val throwErrors = input.throwsErrors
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
        val state = frame.operation.state
        if (state == OperationState.Proposed || state == OperationState.AwaitingApproval) throw beforeGate()
        if (state != OperationState.Authorized || !frame.handlerEntered.compareAndSet(false, true)) throw moreThanOnce()
        val approval = frame.approved ?: throw beforeGate()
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
        val heldAt = frame.held?.let { given -> given.now().let { at -> HeldApproval(given.approval) { at } } }
        val admitted = approval.admission?.let { own ->
            when (val given = toolGate.admitWith(own, heldAt, input.unasked, call.name)) {
                is ToolAdmission.Admitted -> given
                is ToolAdmission.Denied -> throw given.error
                is ToolAdmission.NeedsApproval -> throw approvalNeededError(call.name, "this call")
            }
        }
        // An approval call records that it is executing here, after every middleware, so a middleware answer or a
        // throw before this point leaves the approval unused and no step started.
        currentCoroutineContext()[RunLeaseCheck]?.check()
        currentCoroutineContext()[ChildAncestry]?.check()
        (input.dispatch as? ToolDispatch.Child)?.let { child ->
            if (!frame.starts.compareAndSet(null, true)) throw calledLate(call.name)
            if (!frame.operation.startHandler()) throw moreThanOnce()
            frame.trace?.moved(frame.operation)
            frame.trace?.handOver()
            if (tool.writes) currentCoroutineContext()[WriteCallRecorder]?.record(call.name, gate.idempotencyKey)
            return try {
                child.delegate(gate).withToolCallId(call.id).also { frame.executed.compareAndSet(null, it.outcome) }
            } catch (e: KaitConfigurationException) {
                frame.executed.compareAndSet(null, ToolCallOutcome.Failed)
                throw e
            }
        }
        if (admitted == null) throw IllegalStateException("Only a call to a child agent goes on without an admission.")
        val start = StepStart()
        val lease = try {
            frame.atHandler?.invoke(start) ?: input.onHandler?.invoke(gate, start)
        } catch (e: Throwable) {
            // The tool did not run, but its step may be stored as started: until that is read, no end is claimed for it.
            if (start.mayStand(e)) frame.executed.compareAndSet(null, ToolCallOutcome.Unknown)
            throw e
        }
        if (!frame.starts.compareAndSet(null, true)) {
            // Its middleware ended while the start was recorded: the handler never runs, so the step ends as failed.
            val late = calledLate(call.name)
            frame.failed = { ToolResult(call.id, toolErrorText(call.name, late), isError = true) }
            recordEnd(frame, ToolCallOutcome.Failed, late)
            throw late
        }
        if (!frame.operation.startHandler()) throw moreThanOnce()
        if (tool.writes && input.recordedAs == null) {
            frame.trace?.key = gate.declaredIdempotencyKey?.let { keySource(call.name, it) }
        }
        // The record shows the handler called once the call moved to Executing, and before the handler runs.
        frame.trace?.moved(frame.operation)
        if (tool.writes) currentCoroutineContext()[WriteCallRecorder]?.record(call.name, gate.idempotencyKey)
        var retriesLogged = false
        // The call ends as [result] before the error hook runs: what the hook throws fails the run and changes no outcome.
        fun failedAs(result: ToolResult, error: Throwable): ToolResult {
            frame.returned = result
            frame.executed.compareAndSet(null, result.outcome)
            try {
                reportToolFailure(gate.runId, call.name, error, retriesLogged)
            } catch (thrown: Throwable) {
                if (error !is UnknownToolOutcomeException || isFatal(thrown) || thrown === error) throw thrown
                throw error.apply { addSuppressed(thrown) }
            }
            return result
        }
        val produced = try {
            ToolResult(
                call.id,
                whileRunning(toolRunning(call.name), if (tool.writes) runningWrite(input, gate) else null) {
                    withinLease(lease, gate) {
                        executeWithRetry(
                            gate, admitted,
                            readmit = {
                                toolGate.admitWith(
                                    tool.admit(admitted.arguments, context), heldAt, input.unasked, call.name,
                                )
                            },
                            restrict = { toolGate.restrictionDenial(gate, context) },
                            exhausted = { retriesLogged = true },
                            trace = frame.trace,
                            limit = tool.timeout ?: toolCallTimeout,
                            settled = { frame.executed.get() != null },
                        )
                    }
                },
            )
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            if (tool.writes) {
                val unknown = UnknownToolOutcomeException(
                    call.name, gate.idempotencyKey, cause = e,
                )
                if (throwErrors) throw unknown
                failedAs(unknownResult(call, unknown), unknown)
            } else if (e is TimeoutCancellationException) {
                if (throwErrors) {
                    throw ToolException(
                        call.name,
                        "Tool '${call.name}' timed out inside the tool or a wrapToolCall middleware, " +
                            "not at the run timeout or toolTimeoutMiddleware: ${e.message}",
                        e,
                    )
                }
                failedAs(
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' timed out (${e.message}). Retry with a narrower request.",
                        isError = true,
                    ),
                    e,
                )
            } else {
                if (throwErrors) {
                    throw ToolException(
                        call.name,
                        "Tool '${call.name}' was cancelled while its run was still active: ${e.message}",
                        e,
                    )
                }
                failedAs(
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' was cancelled while its run was still active (${e.message}).",
                        isError = true,
                    ),
                    e,
                )
            }
        } catch (e: UnknownToolOutcomeException) {
            if (throwErrors) throw e
            failedAs(unknownResult(call, e), e)
        } catch (e: KaitConfigurationException) {
            frame.executed.compareAndSet(null, ToolCallOutcome.Failed)
            frame.failed = { ToolResult(call.id, toolErrorText(call.name, e), isError = true) }
            throw e
        } catch (e: ToolDeniedException) {
            val denied = ToolResult(call.id, "Error: tool call denied: ${e.reason}", isError = true)
                .withOutcome(ToolCallOutcome.Rejected)
            frame.failed = { denied }
            if (throwErrors) throw e
            denied
        } catch (e: ToolTimeoutException) {
            val timedOut = ToolResult(
                call.id,
                "Error: Tool '${call.name}' timed out after ${e.timeout} (KAIT-E113). Retry with a narrower request.",
                isError = true,
            )
            frame.failed = { timedOut }
            if (throwErrors) throw e
            failedAs(timedOut, e)
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            val failed = { ToolResult(call.id, toolErrorText(call.name, e), isError = true) }
            frame.failed = failed
            if (throwErrors) {
                throw if (e is ToolException) e
                else ToolException(call.name, "Tool '${call.name}' failed: ${e.message}", e)
            }
            failedAs(failed(), e)
        }
        frame.returned = produced
        frame.executed.compareAndSet(null, produced.outcome)
        return produced
    }

    /** The write [gate] lets through, with the step that records it: its own, or the durable step it runs in. */
    private suspend fun runningWrite(input: ToolInvocation<C>, gate: ToolCallRequest): RunningWrite {
        val around = currentCoroutineContext()[DurableStepElement]
        val runId = if (input.recordedAs == null && around != null) around.state.runId else gate.runId
        return RunningWrite(gate.name, gate.idempotencyKey, runId, input.recordedAs ?: around?.step)
    }

    /**
     * The policy gate, then for a call that has one the approval runtime: [Gated.Finished] when either ended the call,
     * else [Gated.Through]. Throws KAIT-E135 for a call that needs a person on a path that cannot pause, and KAIT-E218
     * for a port write whose key would be its operation id.
     */
    private suspend fun gate(frame: CallFrame<C>, request: ToolCallRequest): Gated {
        val input = frame.input
        val call = input.call
        val tool = frame.tool
        val beforeRun = input.beforeRun
        if ((input.dispatch as? ToolDispatch.Child)?.authorized == true) {
            frame.operation.on(OperationEvent.GateAllowed)
            return Gated.Through(GateApproval(request, admission = null))
        }
        val approval = when (val gate = toolGate.enforcePolicyGate(request, tool, input.context)) {
            is GateDenial -> {
                for (mw in middleware) mw.onToolRejected(request, gate.exception, input.context)
                val denied = frame.operation.end(OperationEvent.GateDenied)
                if (input.throwsErrors) throw gate.exception
                val text = input.edit?.let { editRefusedNotice(it) + gate.text } ?: gate.text
                return Gated.Finished(finishTool(call, input.emit, ToolResult(call.id, text, isError = true).withOutcome(denied)))
            }
            is GateApproval -> gate
        }
        if (approval.admission is ToolAdmission.NeedsApproval && beforeRun == null && !input.unasked) {
            throw approvalNeededError(call.name, "a call that cannot pause, such as a run scope's tool port,")
        }
        frame.operation.on(if (beforeRun == null) OperationEvent.GateAllowed else OperationEvent.ApprovalNeeded)
        if (input.refusesUndeclaredWrite && tool.writes && approval.request.declaredIdempotencyKey == null) {
            throw undeclaredWriteKey(call.name, input.operationId)
        }
        if (beforeRun != null) {
            // The record shows the call awaiting approval before the approval runtime asks or reads one.
            frame.trace?.moved(frame.operation)
            val decided = beforeRun(approval.request)
            decided.event?.let(frame.operation::on)
            decided.result?.let { return Gated.Finished(finishTool(call, input.emit, it)) }
            frame.atHandler = decided.atHandler
            frame.atEnd = decided.atEnd
            frame.held = decided.held
            frame.notice = decided.notice
        }
        return Gated.Through(approval)
    }

    /**
     * Calls [handler] with [approval]'s request, settles the operation with what it returned and records that end, before
     * anyone is told of it: a write whose end the store does not take has an unknown outcome.
     */
    private suspend fun dispatch(
        frame: CallFrame<C>,
        handler: suspend (ToolCallRequest) -> ToolResult,
        approval: GateApproval,
    ): ToolResult {
        val call = frame.input.call
        frame.approved = approval
        val attributes = currentCoroutineContext()[KaitRun]?.attributes
        if (frame.recordsEnd) attributes?.put(RECORDED_END + frame.input.operationId, frame.atRecordedEnd)
        val answered = try {
            handler(approval.request)
        } finally {
            attributes?.remove(RECORDED_END + frame.input.operationId)
            attributes?.remove(THROWN_WRITE + frame.input.operationId)
            attributes?.remove(PAUSED_CALL + frame.input.operationId)
        }
        val returned = settleToolResult(answered, frame.executed.get(), frame.tool.writes).withToolCallId(call.id)
            .let { result -> frame.notice?.takeIf { frame.operation.state == OperationState.Executing }?.let { result.withText(it + result.text) } ?: result }
        val ran = frame.operation.state == OperationState.Executing
        val settled = frame.operation.settle(returned.outcome)
        frame.trace?.let { trace ->
            try {
                trace.moved(frame.operation)
                if (settled == OperationState.Substituted) trace.substituted(returned.outcome)
            } catch (e: Throwable) {
                frame.endLost = ran && frame.tool.writes
                if (isFatal(e) || (e is CancellationException && !cancelledInside(e))) throw e
                // After its handler was called a write whose end is not recorded may have landed: its outcome is unknown.
                if (frame.tool.writes && frame.handlerEntered.get()) {
                    throw UnknownToolOutcomeException(call.name, approval.request.idempotencyKey, cause = e)
                }
                throw e
            }
        }
        if (ran) {
            try {
                frame.stepEnd?.invoke(returned)
            } catch (e: Throwable) {
                frame.endLost = frame.tool.writes
                throw e
            }
            frame.endRecorded = true
        }
        frame.tellEnd(lost = null)
        return returned
    }

    /**
     * Notes a write that ended for the write or durable step it ran in, before a collector that is gone can throw, and
     * sends the call's ToolFinished for [result], also when a write with its own step was cancelled once it ended.
     */
    private suspend fun settle(frame: CallFrame<C>, request: ToolCallRequest, result: ToolResult): ToolResult {
        val call = frame.input.call
        noteWrite(frame, request, unknown = result.outcome == ToolCallOutcome.Unknown)
        frame.input.emit?.let { emit ->
            val event = AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome)
            if (frame.ownStep && !currentCoroutineContext().isActive) sendFinished(emit, event, failure = null) else emit(event)
        }
        return result
    }

    /** Tells the durable step or the write this call ran in, if any, of a write that ended [unknown] or completed. */
    private suspend fun noteWrite(frame: CallFrame<C>, request: ToolCallRequest, unknown: Boolean) {
        val watch = currentCoroutineContext()[EffectWatch]
        if (watch == null || !frame.tool.writes) return
        val toolName = frame.input.call.name
        val sent = frame.approved?.request ?: request
        if (unknown) {
            watch.noteUnknown(UnknownEffect("Tool", toolName, sent.idempotencyKey))
        } else if (frame.executed.get() == ToolCallOutcome.Completed) {
            watch.noteLandedWrite(toolName, sent.idempotencyKey, declared = sent.declaredIdempotencyKey != null)
        }
    }

    /**
     * What a call that threw [e] failed with: [e], unless code around the handler was cut off by a time limit or a
     * cancelled job of its own while nobody had cancelled the run. A write whose handler was running then has an unknown
     * outcome. A child agent's call keeps [e], whose turn [ChildCalls] answers for.
     */
    private suspend fun callFailure(frame: CallFrame<C>, request: ToolCallRequest, e: Throwable): Throwable {
        if (!cancelledInside(e) || frame.input.dispatch is ToolDispatch.Child) return e
        val name = frame.input.call.name
        val ran = frame.executed.get()
        if (frame.tool.writes && frame.operation.state == OperationState.Executing && (ran == null || ran == ToolCallOutcome.Unknown)) {
            return UnknownToolOutcomeException(name, (frame.approved?.request ?: request).idempotencyKey, cause = e)
        }
        return ownFailure(e, "The call of tool '$name', in its allow check or a wrapToolCall middleware,")
    }

    /**
     * Ends a call that threw [e] and rethrows it: records the end of a recorded call whose handler completed or said
     * nothing took effect, moves the operation to the end [e] means, which is Unknown for a write whose end the store did
     * not take, notes a write that ended, sends the call's ToolFinished even under cancellation, and records a port write
     * that a cancellation interrupted after it started.
     */
    private suspend fun settleThrown(frame: CallFrame<C>, request: ToolCallRequest, e: Throwable): Nothing {
        val input = frame.input
        val call = input.call
        val tool = frame.tool
        val operation = frame.operation
        val state = operation.state
        var outcome = thrownOutcome(e, tool.writes, frame.executed.get(), handlerCalled = state == OperationState.Executing, frame.ownStep || frame.endRecorded)
        if (frame.stepStarted && state == OperationState.Executing && outcome != ToolCallOutcome.Unknown && !recordEnd(frame, outcome, e)) {
            frame.endLost = tool.writes
        }
        if (frame.endLost) outcome = ToolCallOutcome.Unknown
        // Its handler ran, or its start may be stored though the handler was never entered.
        val mayHaveRun = state == OperationState.Executing || frame.executed.get() == ToolCallOutcome.Unknown || frame.endLost
        if (!state.terminal) {
            try {
                operation.on(thrownEvent(state, e, outcome))
            } catch (illegal: IllegalStateException) {
                e.addSuppressed(illegal)
            }
        }
        frame.trace?.moved(operation, primary = e)
        // An approval that expired before the call ran ends it Rejected, with the text its turn records.
        val expired = operation.state == OperationState.Expired && e is ExecutionConflictException
        if (expired) outcome = outcomeOf(operation.state) ?: outcome
        noteWrite(frame, request, unknown = outcome == ToolCallOutcome.Unknown && mayHaveRun)
        val started = frame.approved
        if (frame.endLost && started != null) {
            currentCoroutineContext()[RunningCalls]?.ended(runningWrite(input, started.request), recorded = false)
        }
        try {
            frame.tellEnd(e.takeIf { frame.endLost })
        } catch (told: Throwable) {
            if (isFatal(told)) throw told
            if (told !== e) e.addSuppressed(told)
        }
        input.emit?.let { emit ->
            val text = if (expired) approvalExpiredText((e as ExecutionConflictException).approvalId) else "Error: ${e.message ?: e::class.simpleName}"
            sendFinished(emit, AgentEvent.ToolFinished(call.id, call.name, text, isError = true, outcome = outcome), e)
        }
        if (input.recordsInterruptedWrite && e is CancellationException && tool.writes && outcome == ToolCallOutcome.Unknown && started != null) {
            val unknown = UnknownToolOutcomeException(call.name, started.request.idempotencyKey, cause = e)
            currentCoroutineContext()[InterruptedWriteRecorder]?.record(
                call,
                unknownResult(call, unknown),
                e,
            )
        }
        throw e
    }

    /**
     * Records in its step that a call's handler ended with [outcome], completed, failed or denied, with the text the
     * model would have read, before the call throws [failure]. A read, which has no effect to keep, ended as [failure]
     * says when a middleware threw it. False when the step stays started: the store did not take the end, and [failure]
     * holds why, or the handler was not entered, so there is none.
     */
    private suspend fun recordEnd(frame: CallFrame<C>, outcome: ToolCallOutcome, failure: Throwable): Boolean {
        val record = frame.stepEnd ?: return false
        val returned = frame.returned?.takeIf { it.outcome == outcome }
        val failed = frame.failed
        return try {
            val result = returned ?: failed?.invoke()
                ?: failure.takeIf { !frame.tool.writes }
                    ?.let { ToolResult(frame.input.call.id, toolErrorText(frame.input.call.name, it), isError = true).withOutcome(outcome) }
                ?: return false
            record(frame.notice?.let { result.withText(it + result.text) } ?: result)
            true
        } catch (unrecorded: Throwable) {
            if (isFatal(unrecorded)) throw unrecorded
            failure.addSuppressed(unrecorded)
            false
        }
    }

    /**
     * Sends the end of a call, which threw [failure] if any, though the call may be cancelled, for at most
     * [FINISHED_BOUND]: a collector that is gone, or takes no event that long, never holds up the failure.
     */
    suspend fun sendFinished(emit: suspend (AgentEvent) -> Unit, event: AgentEvent.ToolFinished, failure: Throwable?) {
        val sent = try {
            withContext(NonCancellable) { withTimeoutOrNull(FINISHED_BOUND) { emit(event) } }
        } catch (gone: CancellationException) {
            return
        }
        if (sent == null) {
            failure?.addSuppressed(
                IllegalStateException(
                    "The ToolFinished event of tool '${event.name}' was dropped: the collector took no event for $FINISHED_BOUND.",
                ),
            )
        }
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

/**
 * What the model reads when it calls a tool that does not exist: the tools [offered] in that model request, in its
 * order, at most 50 by name; null when no request offered any. The same text as an unmanaged tool port's.
 */
private fun unknownTool(name: String, offered: List<String>?): String {
    val callable = when {
        offered == null -> return "Unknown tool '$name'."
        offered.isEmpty() -> "There is no tool you can call."
        offered.size > 50 -> "Tools you can call: ${offered.take(50).joinToString()} and ${offered.size - 50} more."
        else -> "Tools you can call: ${offered.joinToString()}."
    }
    return "Unknown tool '$name'. $callable"
}

/** What the model reads for [call], a write whose outcome is [unknown]. */
private fun unknownResult(call: ToolCall, unknown: UnknownToolOutcomeException): ToolResult =
    ToolResult(call.id, "Error: ${unknown.message}", isError = true).withOutcome(ToolCallOutcome.Unknown)

/** KAIT-E120 for a middleware that calls its handler, or whose handler reaches the tool, after the middleware ended. */
private fun calledLate(toolName: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E120",
        "wrapToolCall handler for tool '$toolName' was called after the tool call finished, so the tool was not " +
            "executed. Call handler during wrapToolCall, not later.",
    )

/** How long a collector may hold up a call that failed or was cancelled; the same as the default `cleanupTimeout`. */
private val FINISHED_BOUND: Duration = 10.seconds

/** Run attribute, by operation id, of what a call that threw came to, set by `noteThrown`; `listenerMiddleware` reads it by this name. */
private const val THROWN_WRITE: String = "kait.thrownWrite:"

/**
 * Run attribute, by operation id, of the queue whose functions are called once a write's end is recorded, with null, or
 * with what failed when the store did not take it; `listenerMiddleware` adds to it by this name.
 */
private const val RECORDED_END: String = "kait.recordedEnd:"

/**
 * Run attribute, by operation id, of a call to a child agent that paused for a person and so has not ended, set by
 * [ChildCalls] while the call's middleware returns; `listenerMiddleware` reads it by this name.
 */
internal const val PAUSED_CALL: String = "kait.pausedCall:"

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

