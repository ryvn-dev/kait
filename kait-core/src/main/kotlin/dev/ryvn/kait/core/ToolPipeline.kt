@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.LimitClaim
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRefusedBy
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteCallRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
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
    private val files: AgentFiles,
) {
    private val toolsByName: Map<String, Tool> = spec.tools.associateBy { it.name }
    private val childNames: Set<String> = middleware.filterIsInstance<ChildRegistration<*>>().map { it.name }.toSet()
    private val throwOnToolError: Boolean = spec.throwOnToolError
    private val toolErrorText: (String, Throwable) -> String = spec.toolErrorText
    private val onToolError: ((String, Throwable) -> Unit)? = spec.onToolError
    private val toolCallTimeout: Duration? = spec.toolCallTimeout
    private val toolGate = ToolGate(spec.restrictions, approvals)
    private val fileLimits = FileLimits(spec)

    /** The tool by which the model reads on in a cut output; null without a limit, or where the agent has its own of that name. */
    val readingTool: Tool? = spec.maxToolOutputChars?.takeIf { READ_TOOL_OUTPUT !in toolsByName }?.let(::toolOutputReader)
    private val outputLimit = ToolOutputLimit(spec.maxToolOutputChars, readable = readingTool != null)
    private val pages = ToolOutputLimit(limit = null, readable = false)

    /**
     * One call of [tool] past its first checks: what the gate and the approval runtime settle, read when its handler
     * runs, [trace], the call's events in its run's record when the run keeps one, and the [context] its middleware
     * gives back to its handler.
     */
    private class CallFrame<C>(val input: ToolInvocation<C>, val tool: Tool, val trace: ToolTrace?, val context: CallContext) {
        val operation = ToolOperation()
        var approved: GateApproval? = null
        var atHandler: (suspend (StepStart) -> LeaseDeadline?)? = null
        var held: HeldApproval? = null
        var notice: String? = null
        val handlerEntered = AtomicBoolean(false)

        /** Set once the store said, before the handler was called, that another worker moved the run on. */
        @Volatile
        var movedOn: Boolean = false

        /** Why the call was not started, once its step says so; null for a call that was not refused there. */
        @Volatile
        var notStarted: StartRefusal? = null

        /** Which check or approval refused the call here; null for a refusal read back from the call's step. */
        var refusedBy: ToolRefusedBy? = null

        /** The refusal the middleware's rejection hooks are told of: that of a write whose earlier request is not settled. */
        val told: KaitException? get() = notStarted?.takeUnless { it.overLimit }?.denial

        /** Whether a step of the call's own records its start, which can hold what it counts toward its tool's limits. */
        val startsStep: Boolean get() = atHandler != null || input.onHandler != null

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
        var atEnd: (suspend (ToolEnd) -> Unit)? = null

        /** Records the end of a call that has a step of its own in that step; null for any other call. */
        val stepEnd: (suspend (ToolEnd) -> Unit)? get() = atEnd ?: input.onEnd

        /** The end a step took of this call; null while none has. */
        var kept: ToolEnd? = null

        /** Whether the start of the call's handler was recorded in a step of its own, as an approved read's is too. */
        val stepStarted: Boolean get() = starts.get() == true && stepEnd != null

        /**
         * What each listener is told how the call ended with, by the listener, in the order they saw the call begin: its
         * outcome, whether it is an error, and what it failed with, if anything.
         */
        val listeners: MutableMap<Any, suspend (ToolCallOutcome, Boolean, Throwable?) -> Unit> = Collections.synchronizedMap(LinkedHashMap())
    }

    /** One run of a middleware around the rest of its call: whether it [ended], and how many calls of its handler have not. */
    private class Layer {
        val ended = AtomicBoolean(false)
        val inside = AtomicInteger()
    }

    /**
     * What a call came to: the [answer] of its middleware, or the [failure] it threw. A call refused before it reached its
     * middleware, or because an earlier request for its write is not settled, has the [refusal], which their rejection hooks
     * are told of, and one that [waits] for a person is not over.
     * [full] is the text of an answer that the output limit cut.
     */
    private class CallEnd(
        val answer: ToolResult?,
        val failure: Throwable? = null,
        val refusal: KaitException? = null,
        val waits: Boolean = false,
        val full: FullText? = null,
    )

    /** Reports a tool call whose failure the model reads: the hook, or else one WARN line unless [logged] already. */
    private fun reportToolFailure(runId: String, tool: String, error: Throwable, logged: Boolean) {
        val hook = onToolError
        if (hook != null) hook(tool, error) else if (!logged) logToolFailure(runId, tool, error)
    }

    /** What the call of [admission] counts toward its tool's limits. */
    fun claims(admission: ToolAdmission): List<LimitClaim> = toolGate.claims(admission)

    /** The tool the model calls by [name] in the agent's own loop: one of the agent's, or the [readingTool]. */
    fun toolNamed(name: String): Tool? = toolsByName[name] ?: readingTool?.takeIf { it.name == name }

    suspend fun execute(input: ToolInvocation<C>): ToolResult {
        // What ran before this call may have blocked its thread through a cancellation without noticing it.
        currentCoroutineContext().ensureActive()
        val call = input.call
        val recorder = (currentCoroutineContext()[KaitRun] as? LoopRun)?.recorder
        val offered = offeredTo(input)
        val known = toolsByName[call.name]
            ?: readingTool?.takeIf { it.name == call.name && input.origin is ToolCallOrigin.Loop && offered?.contains(it.name) == true }
        if (call.argumentsError != null || known == null) {
            val message = if (call.argumentsError == null) {
                unknownTool(call.name, offered)
            } else {
                "Arguments for tool '${call.name}' were not valid JSON " +
                    "(${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema."
            }
            recordRefused(call, input.recordSource, input.position, if (call.argumentsError != null) "arguments" else "unknownTool")
            if (input.origin is ToolCallOrigin.Loop) keepRefused(call, input.position, message)
            return toolError(call, message, input.emit, input.throwsErrors)
        }
        val tool: Tool = known
        input.emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        val delegation = input.dispatch as? ToolDispatch.Child
        val trace = when {
            recorder == null || delegation?.resumed == true -> null
            // The call is shown as no write of this run: what the child writes, and whether it may be lost, is in the child's record.
            delegation != null -> ToolTrace(recorder, input.recordSource, write = false, delegation.ids, position = input.position)
            input.recordedAs != null -> ToolTrace(recorder, input.recordSource, tool.writes, ownStep = true, position = input.position)
            else -> ToolTrace(
                recorder, input.recordSource, tool.writes,
                within = currentCoroutineContext()[DurableStepElement]?.takeIf { it.state.recorder === recorder }?.step,
                position = input.position,
            )
        }
        val frame = CallFrame(input, tool, trace, CallContext(currentCoroutineContext()))
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
        val request = ToolCallRequest(call, tool).withRunId(runId).withOperationId(input.operationId)
        val end = try {
            askingStore(frame) { trace?.proposed() }
            validate(frame) ?: gate(frame, request) ?: dispatch(frame, wrap(frame)).let { CallEnd(it, refusal = frame.told) }
        } catch (e: Throwable) {
            CallEnd(answer = null, failure = callFailure(frame, request, e), refusal = frame.told)
        }
        return if (end.waits) end.answer!! else finish(frame, request, end)
    }

    /** The tools that the model request behind [input] offered, in its order; null when no request offered any. */
    private fun offeredTo(input: ToolInvocation<C>): List<String>? = input.visible?.filter { toolNamed(it) != null }

    /** Refuses a call from a truncated reply or to a tool its model request did not offer; null when it may go on. */
    private fun validate(frame: CallFrame<C>): CallEnd? {
        val input = frame.input
        val call = input.call
        val visibleTools = input.visible
        val refusal = when {
            input.fromTruncatedReply ->
                "the model reply that made this call was truncated (finishReason=LENGTH), so its arguments may be " +
                    "incomplete; ask the model again"
            visibleTools != null && call.name !in visibleTools ->
                "tool '${call.name}' was not offered in the model request at this step. " + callableTools(offeredTo(input).orEmpty())
            else -> null
        } ?: return null
        frame.trace?.refusal = if (input.fromTruncatedReply) "arguments" else "notOffered"
        val denial = GateDenial(ToolDeniedException(call.name, refusal))
        return refused(frame, OperationEvent.Refused, denial.exception, denial.text)
    }

    /** Ends a call by [event] before it reached its middleware: the model reads [text], or the call throws [refusal]. */
    private fun refused(frame: CallFrame<C>, event: OperationEvent, refusal: KaitException, text: String): CallEnd {
        val outcome = frame.operation.end(event)
        if (frame.input.throwsErrors) return CallEnd(answer = null, failure = refusal, refusal = refusal)
        return CallEnd(ToolResult(frame.input.call.id, text, isError = true).withOutcome(outcome), refusal = refusal)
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
                    throw unknown?.takeUnless { isFatal(e) || (e is CancellationException && !cancelledInside(e)) } ?: e
                }
                val unknown = leftRunning(frame, layer, cause = null)?.takeIf { returned.outcome != ToolCallOutcome.Unknown }
                unknown?.let { logToolFailure(req.runId, tool.name, it) } // the model reads neither the key nor what to do
                settleToolResult(unknown?.let { returned.withText("Error: ${it.forTheModel}") } ?: returned, frame.executed.get(), tool.writes)
                    .also { if (frame.executed.get() != null) frame.returned = it }
            }
        }
        return handler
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
                "A wrapToolCall middleware changed the call of tool '${call.name}' after the policy gate approved it, so " +
                    "the tool was not executed. Pass the request on unchanged in wrapToolCall; rewrite tool arguments in " +
                    "afterModel, before the gate runs.",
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
        currentCoroutineContext().ensureActive()
        askingStore(frame) {
            currentCoroutineContext()[RunLeaseCheck]?.check()
            currentCoroutineContext()[ChildAncestry]?.check()
        }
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
        // Without a step to hold what the call counts nobody asks for it, and the admission itself refuses to run (KAIT-E248).
        val start = StepStart(frame.trace?.recordedCall, if (frame.startsStep) toolGate.claims(admitted) else emptyList())
        val lease = try {
            askingStore(frame) { frame.atHandler?.invoke(start) ?: input.onHandler?.invoke(gate, start) }
        } catch (e: Throwable) {
            // The tool did not run, but its step may be stored as started: until that is read, no end is claimed for it.
            if (start.mayStand(e)) frame.executed.compareAndSet(null, ToolCallOutcome.Unknown)
            throw e
        }
        start.refusal?.let { refusal ->
            frame.notStarted = refusal
            if (refusal.overLimit) frame.trace?.refusal = "limit"
            if (frame.operation.state == OperationState.Authorized) frame.operation.on(OperationEvent.EndedRejected)
            if (throwErrors) throw refusal.denial
            return ToolResult(call.id, refusal.text, isError = true).withOutcome(ToolCallOutcome.Rejected)
        }
        if (!frame.starts.compareAndSet(null, true)) {
            // Its middleware ended while the start was recorded: the handler never runs, so the step ends as failed.
            val late = calledLate(call.name)
            frame.failed = { ToolResult(call.id, toolErrorText(call.name, late), isError = true) }
            closeStep(frame, ToolCallOutcome.Failed, late)?.let { if (it !== late) late.addSuppressed(it) }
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
            ToolResult(call.id, "").withContent(
                whileRunning(toolRunning(call.name), if (tool.writes) runningWrite(input, gate) else null) {
                    withinLease(lease, gate) {
                        executeWithRetry(
                            gate, admitted,
                            readmit = {
                                // The start holds what the call counts, whatever the function says now.
                                toolGate.admitWith(tool.admit(admitted.arguments, context), heldAt, input.unasked, call.name)
                                    .also { if (frame.startsStep) toolGate.claims(it) }
                            },
                            restrict = { toolGate.restrictionDenial(gate, context) },
                            exhausted = { retriesLogged = true },
                            trace = frame.trace,
                            limit = tool.timeout ?: toolCallTimeout,
                            settled = { frame.executed.get() != null },
                            files = (currentCoroutineContext()[KaitRun] as? LoopRun)?.let { ToolFileKeeper(files, fileLimits, it.files, it.runId, call.name) },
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
                        "Error: Tool '${call.name}' timed out (${e.message}). $AFTER_TIMEOUT",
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
                "Error: Tool '${call.name}' timed out after ${e.timeout} (KAIT-E113). $AFTER_TIMEOUT",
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
     * The policy gate, then for a call that has one the approval runtime: how the call ended when either ended it, or
     * that it waits; null for a call that goes on to its middleware as [CallFrame.approved]. Throws KAIT-E135 for a call
     * that needs a person on a path that cannot pause, or that hands work to a child agent through a run scope's port,
     * KAIT-E248 for one that counts toward a limit and has no step, KAIT-E218 for a port write whose key would be its
     * operation id, and KAIT-E146, before any check is asked, for a write in the block of a read step.
     */
    private suspend fun gate(frame: CallFrame<C>, request: ToolCallRequest): CallEnd? {
        val input = frame.input
        val call = input.call
        val tool = frame.tool
        val beforeRun = input.beforeRun
        if (tool.writes) refuseInReadStep("Write tool '${call.name}'")
        if ((input.dispatch as? ToolDispatch.Child)?.authorized == true) {
            frame.operation.on(OperationEvent.GateAllowed)
            frame.trace?.moved(frame.operation)
            frame.approved = GateApproval(request, admission = null)
            return null
        }
        val approval = when (val gate = toolGate.enforcePolicyGate(request, tool, input.context)) {
            is GateDenial -> {
                frame.trace?.refusal = gate.reason
                if (gate.exception is ToolDeniedException) frame.refusedBy = ToolRefusedBy.Check
                val text = input.edit?.let { editRefusedNotice(it) + gate.text } ?: gate.text
                return refused(frame, OperationEvent.GateDenied, gate.exception, text)
            }
            is GateApproval -> gate
        }
        if (approval.admission is ToolAdmission.NeedsApproval && beforeRun == null && !input.unasked) {
            throw approvalNeededError(call.name, "a call that cannot pause, such as a run scope's tool port,")
        }
        if (tool.limits.isNotEmpty() && beforeRun == null && input.onHandler == null) {
            throw limitNeedsStepError(call.name, "a call without a step of its own, such as a run scope's tool port,")
        }
        if (input.origin is ToolCallOrigin.Port && call.name in childNames) throw outsideTurn(call.name)
        frame.operation.on(if (beforeRun == null) OperationEvent.GateAllowed else OperationEvent.ApprovalNeeded)
        if (input.refusesUndeclaredWrite && tool.writes && approval.request.declaredIdempotencyKey == null) {
            throw undeclaredWriteKey(call.name, input.operationId)
        }
        // The record shows a call awaiting approval before the approval runtime asks or reads one.
        askingStore(frame) { frame.trace?.moved(frame.operation) }
        if (beforeRun != null) {
            val decided = askingStore(frame) { beforeRun(approval.request) }
            decided.event?.let(frame.operation::on)
            if (decided.event == OperationEvent.ApprovalDenied || decided.event == OperationEvent.ApprovalExpired) {
                frame.refusedBy = ToolRefusedBy.Approval
            }
            decided.result?.let { return CallEnd(it, waits = decided.event == null) }
            askingStore(frame) { frame.trace?.moved(frame.operation) }
            frame.atHandler = decided.atHandler
            frame.atEnd = decided.atEnd
            frame.held = decided.held
            frame.notice = decided.notice
        }
        frame.approved = approval
        return null
    }

    /** Calls [handler], the outermost middleware, with the approved request and returns what it answered. */
    private suspend fun dispatch(frame: CallFrame<C>, handler: suspend (ToolCallRequest) -> ToolResult): ToolResult {
        val approval = frame.approved ?: throw IllegalStateException("A tool call reaches its middleware only once it is approved.")
        val attributes = currentCoroutineContext()[KaitRun]?.attributes
        attributes?.put(SETTLED + frame.input.operationId, frame.listeners)
        val answered = try {
            handler(approval.request)
        } finally {
            attributes?.remove(SETTLED + frame.input.operationId)
        }
        val notice = frame.notice?.takeIf { frame.operation.state == OperationState.Executing } ?: return answered
        return answered.withText(notice + answered.text)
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
     * Ends a call that [came] to an end: stores how it ended, settles it with what the store said, tells everyone by copying
     * the settlement, and returns its result or throws what it failed with. A failure to tell never changes a settlement.
     * Nobody is told of a call to a child agent that has not ended, or of a call that did not start here because another
     * worker moved the run on: that worker tells how it ends.
     */
    private suspend fun finish(frame: CallFrame<C>, request: ToolCallRequest, came: CallEnd): ToolResult {
        val call = frame.input.call
        val end = asRead(frame, came)
        if (frame.movedOn && frame.executed.get() == null) {
            currentCoroutineContext().ensureActive()
            end.failure?.let { throw it }
        }
        val child = (frame.input.dispatch as? ToolDispatch.Child)?.takeIf { it.resumed || frame.operation.state == OperationState.Executing }
        val settled = if (child == null) {
            store(frame, request, end)
        } else {
            child.keep(settle(factsOf(frame, end), StoredEnd.Stored)) ?: return end.answer ?: throw end.failure!!
        }
        // A call to a child agent that was handed over is kept by [ChildCalls], together with its step.
        if (child == null) keepEnd(frame, end, settled)
        val failure = tell(frame, request, end, settled) ?: return settled.result(call.id)
        val sent = frame.approved?.request
        if (frame.input.recordsInterruptedWrite && failure is CancellationException && frame.tool.writes &&
            settled.outcome == ToolCallOutcome.Unknown && sent != null
        ) {
            val unknown = UnknownToolOutcomeException(call.name, sent.idempotencyKey, cause = failure)
            currentCoroutineContext()[InterruptedWriteRecorder]?.record(call, unknownResult(call, unknown), failure)
        }
        throw failure
    }

    /**
     * [end] with its answer as the model reads it. Only what a tool or the middleware around it answered to a call of the
     * model is fitted: a refusal, a child agent's answer and a call of a run scope's port are given as they are.
     */
    private fun asRead(frame: CallFrame<C>, end: CallEnd): CallEnd {
        val input = frame.input
        val at = input.position?.takeIf { input.origin is ToolCallOrigin.Loop && input.dispatch !is ToolDispatch.Child } ?: return end
        val answer = end.answer?.takeIf { frame.approved != null } ?: return end
        val limit = if (frame.tool === readingTool) pages else outputLimit
        return limit.fit(answer, at).let { CallEnd(it.result, end.failure, end.refusal, end.waits, it.full) }
    }

    /**
     * Keeps for the turn how a call of the model's reply ended. One the approval runtime answered from the call's step or
     * from what its approver said is not kept here: its step says how it ended. Nor is one that did not start because the
     * run was asked to stop: a resume makes it again.
     */
    private suspend fun keepEnd(frame: CallFrame<C>, end: CallEnd, settled: Settlement) {
        if (settled.failure.isStopRefusal && settled.handler == HandlerEnd.NotCalled) return
        val input = frame.input
        val at = input.position?.takeIf { input.origin is ToolCallOrigin.Loop } ?: return
        val sent = frame.approved?.request
        val answered = when {
            settled.handler.answers -> AnsweredBy.Handler
            settled.failure != null || end.refusal != null || frame.notStarted != null -> AnsweredBy.Nobody
            sent != null -> AnsweredBy.Middleware
            else -> return
        }
        val writes = frame.tool.writes
        (currentCoroutineContext()[KaitRun] as? LoopRun)?.calls?.settled(
            SettledCall(
                at, input.call.id, input.call.name, writes, settled.outcome, settled.handler, settled.stored, answered,
                key = sent?.idempotencyKey?.takeIf { writes },
                arguments = sent?.arguments?.takeIf { writes && settled.handler != HandlerEnd.NotCalled },
                kept = frame.kept?.holdsMore == true,
                end = if (settled.failure == null) ToolEnd(settled.result(input.call.id), end.full) else frame.kept,
            ),
        )
    }

    /** Keeps for the turn that [call] was refused with [message] before anything was asked about it. */
    private suspend fun keepRefused(call: ToolCall, position: CallPosition?, message: String) {
        val run = currentCoroutineContext()[KaitRun] as? LoopRun ?: return
        run.calls.settled(
            SettledCall(
                position ?: return, call.id, call.name, toolsByName[call.name]?.writes == true, ToolCallOutcome.Rejected, HandlerEnd.NotCalled,
                if (run.recorder == null) StoredEnd.NoStore else StoredEnd.NothingToStore, AnsweredBy.Nobody,
                end = ToolEnd(refusedResult(call, message)),
            ),
        )
    }

    /** Runs [ask], which asks the store before the handler of [frame] is called, and notes when another worker had moved the run on. */
    private inline fun <T> askingStore(frame: CallFrame<C>, ask: () -> T): T = try {
        ask()
    } catch (e: ExecutionConflictException) {
        if (e.reason == ExecutionConflictReason.StaleVersion || e.reason == ExecutionConflictReason.RunFinished) frame.movedOn = true
        throw e
    }

    /** What [frame] knows of a call that came to [end]. */
    private fun factsOf(frame: CallFrame<C>, end: CallEnd): CallFacts {
        val state = frame.operation.state
        val failure = end.failure
        return CallFacts(
            frame.input.operationId, frame.tool.writes, hasStep = frame.stepStarted, reachedMiddleware = frame.approved != null,
            handlerEnd(frame, failure), end.answer, failure,
            refused = end.refusal != null || frame.notStarted != null,
            expired = (state == OperationState.AwaitingApproval || state == OperationState.Authorized) &&
                failure is ExecutionConflictException && failure.reason == ExecutionConflictReason.ApprovalExpired,
        )
    }

    private fun handlerEnd(frame: CallFrame<C>, failure: Throwable?): HandlerEnd {
        val state = frame.operation.state
        return when (frame.executed.get()) {
            ToolCallOutcome.Completed -> HandlerEnd.Returned
            ToolCallOutcome.Failed -> HandlerEnd.FailedNothingDone
            ToolCallOutcome.Rejected -> HandlerEnd.Refused
            ToolCallOutcome.Cancelled -> HandlerEnd.Cancelled
            ToolCallOutcome.Unknown -> if (state == OperationState.Executing) HandlerEnd.OutcomeUnknown else HandlerEnd.StartMayStand
            null -> when {
                state == OperationState.Executing -> if (frame.tool.writes) HandlerEnd.FailedNothingDone else HandlerEnd.StillRunning
                // The approval runtime was cut off while it read the call's step, which may hold a start.
                state == OperationState.AwaitingApproval && frame.tool.writes && failure is CancellationException -> HandlerEnd.StartMayStand
                else -> HandlerEnd.NotCalled
            }
        }
    }

    /**
     * Stores how a call that came to [end] ended, and settles it with what the store said. The step of a call that has one
     * is where its end is kept, before the run's record copies it; the record keeps that of any other, except that of a
     * read whose message would lose some of it, which gets a step here. An end that is not taken where it is kept is lost,
     * and a copy that is not taken stops the run.
     */
    private suspend fun store(frame: CallFrame<C>, request: ToolCallRequest, end: CallEnd): Settlement {
        val facts = factsOf(frame, end)
        val known = settle(facts, if (frame.stepStarted) StoredEnd.Stored else StoredEnd.NothingToStore)
        val ends = frame.operation.state == OperationState.Executing &&
            known.outcome != ToolCallOutcome.Unknown && known.outcome != ToolCallOutcome.Cancelled
        val keep = frame.input.keepsRead?.takeIf { ends && !frame.stepStarted && !frame.tool.writes && known.returned }
        if (keep != null) {
            val end = ToolEnd(known.result(frame.input.call.id), end.full)
            if (end.needsStep) {
                failureOf { keep(end) }?.let { unkept -> return lostInRecord(frame, request, facts, unkept).also { record(frame, it) } }
                frame.kept = end
            }
        }
        val hasStep = frame.stepStarted || frame.kept != null
        val stored = when {
            !hasStep && frame.trace == null -> StoredEnd.NoStore
            ends -> StoredEnd.Stored
            else -> StoredEnd.NothingToStore
        }
        if (frame.stepStarted && ends) {
            val unstored = if (end.failure == null) {
                val inStep = ToolEnd(known.result(frame.input.call.id), end.full)
                failureOf {
                    frame.stepEnd?.invoke(inStep)
                    frame.kept = inStep
                }
            } else {
                closeStep(frame, known.outcome, end.failure)
            }
            if (unstored != null) {
                return settle(facts.failed(callFailure(frame, request, unstored)), StoredEnd.Lost).also { record(frame, it) }
            }
        }
        val settled = settle(facts, stored)
        val unrecorded = record(frame, settled) ?: return settled
        val lost = ends && !hasStep && (end.failure == null || frame.trace?.keepsEnd == true)
        return if (lost) lostInRecord(frame, request, facts, unrecorded) else settled.failed(callFailure(frame, request, unrecorded))
    }

    /** How a call of [facts] ended whose handler ended, when the one place that keeps that end did not take it for [failure]. */
    private suspend fun lostInRecord(frame: CallFrame<C>, request: ToolCallRequest, facts: CallFacts, failure: Throwable): Settlement {
        val cutOff = failure is CancellationException && !cancelledInside(failure)
        if (!frame.tool.writes) {
            // A read that the run's own end cut off here is cancelled like any other: the store refused nothing.
            return settle(facts.failed(callFailure(frame, request, failure)), if (cutOff) StoredEnd.NothingToStore else StoredEnd.Lost)
        }
        val sent = frame.approved?.request ?: request
        val unknown = if (facts.failure != null || cutOff || isFatal(failure)) {
            failure
        } else {
            UnknownToolOutcomeException(sent.name, sent.idempotencyKey, cause = failure)
        }
        return settle(facts.failed(unknown), StoredEnd.Lost)
    }

    /**
     * Records in its step that a call whose handler ended with [outcome] threw [failure], with the text the model would
     * have read. Null once the step holds it, else what kept it from it: [failure] itself for a write that has no result,
     * because its handler was never entered.
     */
    private suspend fun closeStep(frame: CallFrame<C>, outcome: ToolCallOutcome, failure: Throwable): Throwable? {
        val call = frame.input.call
        return failureOf {
            val result = frame.returned?.takeIf { it.outcome == outcome } ?: frame.failed?.invoke()
                ?: if (frame.tool.writes) return failure else ToolResult(call.id, toolErrorText(call.name, failure))
            val kept = result.withIsError(outcome != ToolCallOutcome.Completed).withOutcome(outcome)
            val read = asRead(frame, CallEnd(frame.notice?.let { kept.withText(it + kept.text) } ?: kept))
            val inStep = ToolEnd(read.answer!!, read.full)
            frame.stepEnd?.invoke(inStep)
            frame.kept = inStep
        }
    }

    /**
     * Moves the call to the end [settled] gives it and records that in the run's record. Null once it is recorded, else
     * what kept it from it; the failure of a call that threw then holds why.
     */
    private suspend fun record(frame: CallFrame<C>, settled: Settlement): Throwable? {
        val operation = frame.operation
        val failure = settled.failure
        if (failure == null) {
            if (!operation.state.terminal) operation.settle(settled.outcome)
            val trace = frame.trace ?: return null
            return failureOf {
                trace.moved(operation)
                if (operation.state == OperationState.Substituted) trace.substituted(settled.outcome)
            }
        }
        if (failure is LimitExceededException) frame.trace?.refusal = "limit"
        if (failure.isStopRefusal) frame.trace?.refusal = "stop"
        if (!operation.state.terminal) {
            try {
                operation.on(thrownEvent(operation.state, failure, settled.outcome))
            } catch (illegal: IllegalStateException) {
                failure.addSuppressed(illegal)
            }
        }
        return failure.takeIf { frame.trace?.movedQuietly(operation, primary = failure) == false }
    }

    /**
     * Tells everyone in [Settlement.hears] how the call ended, each once, and the middleware's rejection hooks of a call
     * that was refused. Returns what the call failed with, if anything, which holds what a listener or a hook threw.
     */
    private suspend fun tell(frame: CallFrame<C>, request: ToolCallRequest, end: CallEnd, settled: Settlement): Throwable? {
        noteEnd(frame, request, settled)
        var failure = settled.failure
        if (Reader.Listener in settled.hears) {
            for (told in synchronized(frame.listeners) { frame.listeners.values.toList() }.asReversed()) {
                failureOf { told(settled.outcome, settled.isError, settled.failure) }
                    ?.let { failure = firstFailure(failure, callFailure(frame, request, it)) }
            }
        }
        end.refusal?.let { refusal ->
            failureOf { for (mw in middleware) mw.onToolRejected(request, refusal, frame.input.context) }
                ?.let { failure = firstFailure(failure, callFailure(frame, request, it)) }
        }
        refusedBy(frame, settled)?.let { by ->
            failureOf { for (mw in middleware) mw.onToolRefused(request, by, frame.input.context) }
                ?.let { failure = firstFailure(failure, callFailure(frame, request, it)) }
        }
        val emit = frame.input.emit
        if (emit != null && Reader.Stream in settled.hears) {
            val event = settled.event(frame.input.call)
            // A collector that leaves throws what its flow expects back, so that reaches it unchanged.
            failureOf { if (failure == null && currentCoroutineContext().isActive) emit(event) else sendFinished(emit, event, failure) }
                ?.let { failure = firstFailure(failure, it) }
        }
        return failure
    }

    /** What refused a call that [settled] without its handler; null for any other call and for one something else refused. */
    private fun refusedBy(frame: CallFrame<C>, settled: Settlement): ToolRefusedBy? {
        if (settled.outcome != ToolCallOutcome.Rejected || settled.handler != HandlerEnd.NotCalled) return null
        val failure = settled.failure
        return when {
            frame.refusedBy != null -> frame.refusedBy
            frame.notStarted?.overLimit == true || failure is LimitExceededException -> ToolRefusedBy.Limit
            failure is ExecutionConflictException && failure.reason == ExecutionConflictReason.ApprovalExpired -> ToolRefusedBy.Approval
            else -> null
        }
    }

    /**
     * Notes how a write ended for the write or durable step it ran in, and for the time limits around it when the store
     * did not take its end.
     */
    private suspend fun noteEnd(frame: CallFrame<C>, request: ToolCallRequest, settled: Settlement) {
        if (!frame.tool.writes) return
        val sent = frame.approved?.request ?: request
        if (settled.stored == StoredEnd.Lost) {
            currentCoroutineContext()[RunningCalls]?.ended(runningWrite(frame.input, sent), recorded = false)
        }
        val watch = currentCoroutineContext()[EffectWatch] ?: return
        if (settled.outcome == ToolCallOutcome.Unknown) {
            if (settled.handler != HandlerEnd.NotCalled || settled.failure == null) {
                watch.noteUnknown(UnknownEffect("Tool", sent.name, sent.idempotencyKey))
            }
        } else if (settled.handler == HandlerEnd.Returned) {
            watch.noteLandedWrite(sent.name, sent.idempotencyKey, declared = sent.declaredIdempotencyKey != null)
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

    /** Refuses [call], a call of the model under [operationId], before anything is asked about it, with [message]. */
    suspend fun refuse(
        call: ToolCall,
        operationId: String,
        position: CallPosition,
        message: String,
        emit: (suspend (AgentEvent) -> Unit)?,
        reason: String? = null,
    ): ToolResult {
        recordRefused(call, "call:$operationId", position, reason)
        keepRefused(call, position, message)
        return toolError(call, message, emit, throwOnToolError)
    }

    private suspend fun recordRefused(call: ToolCall, source: String, position: CallPosition?, reason: String?) {
        val recorder = (currentCoroutineContext()[KaitRun] as? LoopRun)?.recorder ?: return
        val trace = ToolTrace(recorder, source, write = toolsByName[call.name]?.writes == true, position = position)
        trace.refusal = reason
        trace.refused()
    }

    /** Refuses a call that never had a tool to run, with [message] for the model and the stream; throws it instead when [throwErrors]. */
    private suspend fun toolError(
        call: ToolCall,
        message: String,
        emit: (suspend (AgentEvent) -> Unit)?,
        throwErrors: Boolean,
    ): ToolResult {
        val refused = refusedResult(call, message)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit?.invoke(AgentEvent.ToolFinished(call.id, call.name, refused.text, refused.isError, refused.outcome))
        if (throwErrors) throw ToolException(call.name, message)
        return refused
    }

    private fun refusedResult(call: ToolCall, message: String): ToolResult =
        ToolResult(call.id, "Error: $message", isError = true).withOutcome(ToolOperation().end(OperationEvent.Refused))
}

/**
 * What the model reads when it calls a tool that does not exist, with the tools [offered] in that model request; null when
 * no request offered any. The same text as an unmanaged tool port's.
 */
private fun unknownTool(name: String, offered: List<String>?): String =
    if (offered == null) "Unknown tool '$name'." else "Unknown tool '$name'. ${callableTools(offered)}."

/** The tools a model request [offered], in its order and at most 50 by name, for the model that called another one. */
private fun callableTools(offered: List<String>): String = when {
    offered.isEmpty() -> "There is no tool you can call"
    offered.size > 50 -> "Tools you can call: ${offered.take(50).joinToString()} and ${offered.size - 50} more"
    else -> "Tools you can call: ${offered.joinToString()}"
}

/** What [block] threw, a cancellation included; null when it returned. */
private inline fun failureOf(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (e: Throwable) {
        e
    }

/** What the model reads for [call], a write whose outcome is [unknown]: a sentence, and not what a developer has to do. */
private fun unknownResult(call: ToolCall, unknown: UnknownToolOutcomeException): ToolResult =
    ToolResult(call.id, "Error: ${unknown.forTheModel}", isError = true).withOutcome(ToolCallOutcome.Unknown)

/** KAIT-E120 for a middleware that calls its handler, or whose handler reaches the tool, after the middleware ended. */
private fun calledLate(toolName: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E120",
        "wrapToolCall handler for tool '$toolName' was called after the tool call finished, so the tool was not " +
            "executed. Call handler during wrapToolCall, not later.",
    )

/** How long a collector may hold up a call that failed or was cancelled; the same as the default `cleanupTimeout`. */
private val FINISHED_BOUND: Duration = 10.seconds

/**
 * Run attribute, by operation id, of the functions that tell each listener how a managed call ended: set while the call's
 * middleware runs, and each called once, when the call is settled. A call that waits or pauses for a person has not ended,
 * so none is called. `listenerMiddleware` adds its own by this name.
 */
private const val SETTLED: String = "kait.settled:"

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

/** What the model is told to do after a read timed out. */
private const val AFTER_TIMEOUT: String =
    "Call it again with arguments that make it do less, such as a smaller range: the same request is likely to time out again."
