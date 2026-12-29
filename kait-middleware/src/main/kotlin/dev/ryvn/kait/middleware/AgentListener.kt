package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolRefusedBy
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Observes a run via [listenerMiddleware]; every callback defaults to a no-op and receives the run context. */
public interface AgentListener<in C> {
    /** Called at run start, before the first model call. */
    public suspend fun onRunStart(context: C) {}

    /** Called after each model call, including failures and timeouts; plain cancellation is not recorded. */
    public suspend fun onModelCall(call: ModelCallRecord, context: C) {}

    /**
     * Called once for each tool call that reached this listener, whether it returned a result (error or not) or threw:
     * after every `wrapToolCall` middleware around it, and once a store that keeps the call's end has it. A write that
     * the run's timeout or a cancellation cut off, or whose end the store did not take, is recorded as `Unknown`: it may
     * have taken effect. A read that a timeout cut off is recorded as `Cancelled`; plain cancellation of a read is not
     * recorded. A call to a child agent that pauses for a person, or stops and can be resumed, is not recorded then but
     * once, when it ends after a resume, with the time it took in that resume. A call that did not start because another
     * worker moved its run on is not recorded either: that worker's listener hears how it ends. A resume that reads a
     * call's end back from the store does not call this: after a crash between storing the end and this call, only the
     * store has it.
     */
    public suspend fun onToolCall(call: ToolCallRecord, context: C) {}

    /**
     * Experimental: called once for each tool call that its `allow` check or a restriction, a person or a limit refused
     * before its handler ran, as [AgentMiddleware.onToolRefused] says. [onToolCall] is not called for one that a check or a
     * person refused; for one over a limit it is called too, with the outcome `Rejected`, when the call reached this
     * listener.
     */
    @ExperimentalKaitApi
    public suspend fun onToolRefused(refusal: ToolRefusalRecord, context: C) {}

    /** Called when the run ends, with its step count, cumulative usage, and [RunEnd]. */
    public suspend fun onRunEnd(run: RunSummary, context: C) {}
}

/** One model call as seen by [AgentListener.onModelCall]; on failure [usage] and [finishReason] are null and [error] is set. */
public class ModelCallRecord internal constructor(
    /** Id of the run that made this call; empty outside a Kait run. */
    public val runId: String,
    /** Zero-based agent step of this model call. */
    public val step: Int,
    /** Wall time of the call as wrapped by this middleware, measured with the middleware's time source. */
    public val duration: Duration,
    /** Token usage reported by the provider; null on failure or when the provider reports none. */
    public val usage: Usage?,
    /** Why generation stopped; null when the call failed before a response. */
    public val finishReason: FinishReason?,
    /** Tool calls requested by this response; 0 on failure. */
    public val toolCallCount: Int,
    /** Failure that ended the call, or null on success. */
    public val error: Throwable?,
    /** Provider attempts this call took; at least 1. */
    public val attempts: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is ModelCallRecord &&
            runId == other.runId &&
            step == other.step &&
            duration == other.duration &&
            usage == other.usage &&
            finishReason == other.finishReason &&
            toolCallCount == other.toolCallCount &&
            error == other.error &&
            attempts == other.attempts

    override fun hashCode(): Int =
        listOf(runId, step, duration, usage, finishReason, toolCallCount, error, attempts).hashCode()

    override fun toString(): String =
        "ModelCallRecord(runId=$runId, step=$step, duration=$duration, usage=$usage, finishReason=$finishReason, " +
            "toolCallCount=$toolCallCount, error=$error, attempts=$attempts)"
}

/** One tool call as seen by [AgentListener.onToolCall]. */
public class ToolCallRecord internal constructor(
    /** Id of the run that made this call; empty outside a Kait run. */
    public val runId: String,
    /** Registered tool name. */
    public val name: String,
    /** Provider-assigned id of the tool call. */
    public val toolCallId: String,
    /** Wall time of the tool call, without storing its end, measured with the middleware's time source. */
    public val duration: Duration,
    /** True when the call returned an error result or threw. */
    public val isError: Boolean,
    /**
     * How the call ended, as [dev.ryvn.kait.AgentEvent.ToolFinished] says. A write keeps what its handler came to,
     * whatever a middleware returned or threw after it, and is `Unknown` when it may have taken effect. A call whose
     * start may be stored although its handler did not run is `Unknown` too, as is a write or a call after approval
     * whose end the store did not take. A read is `Failed` when a middleware threw after it, and `Cancelled` when it was
     * cut off. `Rejected` is a call that a middleware or a call limit refused before its handler ran, or that its
     * handler refused.
     */
    public val outcome: ToolCallOutcome,
    /** Exception of the tool, a middleware or the store that ended the call, or null when it returned a result (even an error result). */
    public val error: Throwable?,
) {
    override fun equals(other: Any?): Boolean =
        other is ToolCallRecord &&
            runId == other.runId &&
            name == other.name &&
            toolCallId == other.toolCallId &&
            duration == other.duration &&
            isError == other.isError &&
            outcome == other.outcome &&
            error == other.error

    override fun hashCode(): Int = listOf(runId, name, toolCallId, duration, isError, outcome, error).hashCode()

    override fun toString(): String =
        "ToolCallRecord(runId=$runId, name=$name, toolCallId=$toolCallId, duration=$duration, isError=$isError, " +
            "outcome=$outcome, error=$error)"
}

/** Experimental: one refused tool call as seen by [AgentListener.onToolRefused]. */
@ExperimentalKaitApi
public class ToolRefusalRecord internal constructor(
    /** Id of the run that made this call; empty outside a Kait run. */
    public val runId: String,
    /** Registered tool name. */
    public val name: String,
    /** Provider-assigned id of the tool call. */
    public val toolCallId: String,
    /** What refused the call. */
    public val by: ToolRefusedBy,
) {
    override fun equals(other: Any?): Boolean =
        other is ToolRefusalRecord && runId == other.runId && name == other.name && toolCallId == other.toolCallId && by == other.by

    override fun hashCode(): Int = listOf(runId, name, toolCallId, by).hashCode()

    override fun toString(): String = "ToolRefusalRecord(runId=$runId, name=$name, toolCallId=$toolCallId, by=$by)"
}

/** End-of-run totals passed to [AgentListener.onRunEnd]. */
public class RunSummary internal constructor(
    /** Id of the run that ended; empty outside a Kait run. */
    public val runId: String,
    /** Agent state's step when the run ended. */
    public val steps: Int,
    /** Cumulative token usage over the whole run. */
    public val usage: Usage,
    /** How the run ended. */
    public val end: RunEnd,
) {
    override fun equals(other: Any?): Boolean =
        other is RunSummary && runId == other.runId && steps == other.steps && usage == other.usage && end == other.end

    override fun hashCode(): Int = listOf(runId, steps, usage, end).hashCode()

    override fun toString(): String = "RunSummary(runId=$runId, steps=$steps, usage=$usage, end=$end)"
}

/** What [listenerMiddleware] does when a listener callback throws: `Continue` swallows it (after `onListenerError`), `Throw` propagates it. */
public enum class ListenerFailureBehavior { Continue, Throw }

/**
 * Reports run, model-call, and tool-call events to [listener]; listener failures default to `Continue` and are reported
 * to [onListenerError]. Without one, the first failure of this listener is logged at WARN through SLF4J (logger
 * `dev.ryvn.kait.middleware.ListenerMiddleware`, with the run id and listener class) and later ones are not.
 */
public fun <C> listenerMiddleware(
    listener: AgentListener<C>,
    onListenerFailure: ListenerFailureBehavior = ListenerFailureBehavior.Continue,
    onListenerError: (Throwable) -> Unit = WarnOnFirstListenerFailure,
    timeSource: TimeSource = TimeSource.Monotonic,
): AgentMiddleware<C> = ListenerMiddleware(listener, timeSource, onListenerFailure, onListenerError)

internal class ListenerMiddleware<C>(
    private val listener: AgentListener<C>,
    private val timeSource: TimeSource,
    private val onListenerFailure: ListenerFailureBehavior,
    private val onListenerError: (Throwable) -> Unit,
) : AgentMiddleware<C> {
    private val warned = AtomicBoolean(false)

    override suspend fun beforeAgent(state: AgentState, context: C): AgentState {
        deliver { listener.onRunStart(context) }
        return state
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val start = timeSource.markNow()
        val attemptsBefore = currentCoroutineContext()[KaitRun]?.providerAttemptCount() ?: 0
        val response = try {
            handler(request)
        } catch (e: CancellationException) {
            // A timeout (the run `timeout` or a wrapper's withTimeout) or a cancelled job of the model's own cut this
            // call off: it failed and still counts. A cancellation of the run is not a failure and is not recorded.
            if (e is TimeoutCancellationException || currentCoroutineContext().isActive) {
                val record = ModelCallRecord(runId(), request.step, start.elapsedNow(), null, null, 0, e, attemptsSince(attemptsBefore))
                deliverAfterFailure(e) { listener.onModelCall(record, context) }
            }
            throw e
        } catch (e: Exception) {
            val record = ModelCallRecord(runId(), request.step, start.elapsedNow(), null, null, 0, e, attemptsSince(attemptsBefore))
            deliverAfterFailure(e) { listener.onModelCall(record, context) }
            throw e
        }
        val record = ModelCallRecord(
            runId = runId(),
            step = request.step,
            duration = start.elapsedNow(),
            usage = response.usage,
            finishReason = response.finishReason,
            toolCallCount = response.message.toolCalls.size,
            error = null,
            attempts = attemptsSince(attemptsBefore),
        )
        deliver { listener.onModelCall(record, context) }
        return response
    }

    private suspend fun runId(): String = currentCoroutineContext()[KaitRun]?.runId ?: ""

    private suspend fun attemptsSince(before: Int): Int =
        ((currentCoroutineContext()[KaitRun]?.providerAttemptCount() ?: before) - before)
            .coerceAtLeast(1)

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        @OptIn(ExperimentalKaitApi::class)
        @Suppress("UNCHECKED_CAST")
        val settled = currentCoroutineContext()[KaitRun]?.attributes?.get("kait.settled:${request.operationId}")
            as? MutableMap<Any, suspend (ToolCallOutcome, Boolean, Throwable?) -> Unit>
            ?: return reportUnsettled(request, context, handler)
        val start = timeSource.markNow()
        val runId = toolRunId(request)
        val took = AtomicReference<Duration?>()
        val thrown = AtomicReference<Throwable?>()
        settled.putIfAbsent(this) { outcome, isError, failure ->
            val error = if (isError) thrown.get() ?: failure else null
            deliverEnd(ToolCallRecord(runId, request.name, request.call.id, took.get() ?: start.elapsedNow(), isError, outcome, error), context)
        }
        return try {
            handler(request)
        } catch (e: Throwable) {
            thrown.set(e)
            throw e
        } finally {
            took.set(start.elapsedNow())
        }
    }

    @ExperimentalKaitApi
    override suspend fun onToolRefused(request: ToolCallRequest, by: ToolRefusedBy, context: C) {
        deliver { listener.onToolRefused(ToolRefusalRecord(toolRunId(request), request.name, request.call.id, by), context) }
    }

    /** Tells the listener of [call], for a bounded time when it failed or its run is over. */
    private suspend fun deliverEnd(call: ToolCallRecord, context: C) {
        if (call.error == null && currentCoroutineContext().isActive) {
            deliver { listener.onToolCall(call, context) }
        } else {
            deliverAfterFailure(call.error) { listener.onToolCall(call, context) }
        }
    }

    /** Reports a call that a runtime runs which sends no `kait.settled:` attribute, from what the handler returned or threw. */
    private suspend fun reportUnsettled(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val start = timeSource.markNow()
        val result = try {
            handler(request)
        } catch (e: CancellationException) {
            // A write that was cut off may have taken effect, so it is recorded whoever cancelled it. A read has no
            // effect to look for: a cancellation of the run is not recorded, and a time limit or cancelled job of code
            // inside the call is its failure, as for a model call.
            val inside = currentCoroutineContext().isActive
            val noted = notedEnd(request)
            if (noted != null || request.tool.writes || e is TimeoutCancellationException || inside) {
                val outcome = noted ?: when {
                    request.tool.writes -> ToolCallOutcome.Unknown
                    inside -> ToolCallOutcome.Failed
                    else -> ToolCallOutcome.Cancelled
                }
                tellEnd(request, start.elapsedNow(), isError = true, outcome, e, context)
            }
            throw e
        } catch (e: Exception) {
            val outcome = notedEnd(request) ?: when (e) {
                is UnknownToolOutcomeException -> ToolCallOutcome.Unknown
                is ToolDeniedException, is LimitExceededException -> ToolCallOutcome.Rejected
                else -> ToolCallOutcome.Failed
            }
            tellEnd(request, start.elapsedNow(), isError = true, outcome, e, context)
            throw e
        }
        tellEnd(request, start.elapsedNow(), result.isError, result.outcome, error = null, context)
        return result
    }

    /**
     * Tells the listener how a call ended: at once, or for a write whose end the runtime records, once it is recorded. A
     * write whose end the store did not take is unknown. A call to a child agent that paused has not ended, so the
     * listener is told of it when a resumed call does.
     */
    @OptIn(ExperimentalKaitApi::class)
    private suspend fun tellEnd(
        request: ToolCallRequest,
        duration: Duration,
        isError: Boolean,
        outcome: ToolCallOutcome,
        error: Throwable?,
        context: C,
    ) {
        val attributes = currentCoroutineContext()[KaitRun]?.attributes
        if (attributes?.containsKey("kait.pausedCall:${request.operationId}") == true) return
        val runId = toolRunId(request)
        val tell: suspend (Throwable?) -> Unit = { unrecorded ->
            val failure = error ?: unrecorded
            val record = ToolCallRecord(
                runId, request.name, request.call.id, duration, isError || unrecorded != null,
                if (unrecorded == null) outcome else ToolCallOutcome.Unknown, failure,
            )
            deliverEnd(record, context)
        }
        @Suppress("UNCHECKED_CAST")
        val recordedEnd = attributes?.get("kait.recordedEnd:${request.operationId}")
            as? MutableCollection<suspend (Throwable?) -> Unit>
        if (recordedEnd == null) tell(null) else recordedEnd += tell
    }

    /**
     * What the runtime says a call that threw came to, as its ToolFinished will: a write whose handler was called, or a
     * call whose start may be recorded.
     */
    @OptIn(ExperimentalKaitApi::class)
    private suspend fun notedEnd(request: ToolCallRequest): ToolCallOutcome? =
        currentCoroutineContext()[KaitRun]?.attributes?.get("kait.thrownWrite:${request.operationId}") as? ToolCallOutcome

    private suspend fun toolRunId(request: ToolCallRequest): String = request.runId.ifEmpty { runId() }

    override suspend fun afterAgent(
        state: AgentState,
        end: RunEnd,
        context: C,
    ): AgentState {
        deliver { listener.onRunEnd(RunSummary(runId(), state.step, state.usage, end), context) }
        return state
    }

    /**
     * Calls [callback], whose failure is reported and, when the listener may fail the run, thrown. A cancellation is the
     * run's only when the run's coroutine is cancelled; else a time limit or a cancelled job of the listener's own ended
     * the callback, a failure like any other.
     */
    private suspend fun deliver(callback: suspend () -> Unit) {
        try {
            callback()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            report(e)
            if (onListenerFailure == ListenerFailureBehavior.Throw) {
                throw IllegalStateException(
                    "Listener ${listener::class.java.name} was cut off by a time limit or a cancelled job of its own while " +
                        "the run was still active: ${e.message}",
                    e,
                )
            }
        } catch (e: Exception) {
            report(e)
            if (onListenerFailure == ListenerFailureBehavior.Throw) throw e
        }
    }

    private suspend fun report(failure: Exception) {
        if (onListenerError !== WarnOnFirstListenerFailure) return onListenerError(failure)
        if (!warned.compareAndSet(false, true)) return
        log.atWarn()
            .addKeyValue("runId", runId())
            .addKeyValue("listener", listener::class.java.name)
            .setCause(failure)
            .log("A run listener failed; later failures of this listener are not logged")
    }

    /** Tells the listener of a call, which ended in [failure] if any, though it may be cancelled, for at most [AFTER_FAILURE_BOUND]. */
    private suspend fun deliverAfterFailure(failure: Throwable?, deliver: suspend () -> Unit) {
        withContext(NonCancellable) {
            val problem = try {
                if (withTimeoutOrNull(AFTER_FAILURE_BOUND) { deliver() } != null) return@withContext
                IllegalStateException(
                    "Listener ${listener::class.java.name} was stopped $AFTER_FAILURE_BOUND after a failed or cancelled call it was told of. " +
                        "Hand slow work to a queue instead of waiting for it in a listener.",
                )
            } catch (e: Exception) {
                e
            }
            if (problem !== failure) {
                failure?.addSuppressed(problem)
                report(problem)
            }
        }
    }
}

internal object WarnOnFirstListenerFailure : (Throwable) -> Unit {
    override fun invoke(failure: Throwable) = Unit
}

private val AFTER_FAILURE_BOUND = 10.seconds

private val log = LoggerFactory.getLogger(ListenerMiddleware::class.java)
