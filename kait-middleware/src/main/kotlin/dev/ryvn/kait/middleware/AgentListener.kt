package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Observes a run via [listenerMiddleware]; every callback defaults to a no-op and receives the run context. */
public interface AgentListener<in C> {
    /** Called at run start, before the first model call. */
    public suspend fun onRunStart(context: C) {}

    /** Called after each model call, including failures and timeouts; plain cancellation is not recorded. */
    public suspend fun onModelCall(call: ModelCallRecord, context: C) {}

    /** Called after each tool call, whether it returned a result (error or not) or threw; plain cancellation is not recorded. */
    public suspend fun onToolCall(call: ToolCallRecord, context: C) {}

    /** Called when the run ends, with its step count, cumulative usage, and [RunEnd]. */
    public suspend fun onRunEnd(run: RunSummary, context: C) {}
}

/** One model call as seen by [AgentListener.onModelCall]; on failure [usage] and [finishReason] are null and [error] is set. */
public data class ModelCallRecord(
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
    /** Provider attempts this call took (the middleware reports at least 1); defaults to 1 when constructed directly. */
    public val attempts: Int = 1,
)

/** One tool call as seen by [AgentListener.onToolCall]. */
public data class ToolCallRecord(
    /** Registered tool name. */
    public val name: String,
    /** Provider-assigned id of the tool call. */
    public val toolCallId: String,
    /** Wall time of the tool call, measured with the middleware's time source. */
    public val duration: Duration,
    /** True when the tool returned an error result or threw. */
    public val isError: Boolean,
    /** Exception the tool threw, or null when it returned a result (even an error result). */
    public val error: Throwable?,
)

/** End-of-run totals passed to [AgentListener.onRunEnd]. */
public data class RunSummary(
    /** Agent state's step when the run ended. */
    public val steps: Int,
    /** Cumulative token usage over the whole run. */
    public val usage: Usage,
    /** How the run ended; defaults to [RunEnd.Completed] with an empty result when constructed directly. */
    public val end: RunEnd = RunEnd.Completed(
        AgentResult("", emptyList(), usage, FinishReason.Stop),
    ),
)

/** What [listenerMiddleware] does when a listener callback throws: `Continue` swallows it (after `onListenerError`), `Throw` propagates it. */
public enum class ListenerFailureBehavior { Continue, Throw }

/** Reports run, model-call, and tool-call events to [listener]; listener failures default to `Continue` and are reported to [onListenerError]. */
public fun <C> listenerMiddleware(
    listener: AgentListener<C>,
    timeSource: TimeSource = TimeSource.Monotonic,
    onListenerFailure: ListenerFailureBehavior = ListenerFailureBehavior.Continue,
    onListenerError: (Throwable) -> Unit = {},
): AgentMiddleware<C> = ListenerMiddleware(listener, timeSource, onListenerFailure, onListenerError)

internal class ListenerMiddleware<C>(
    private val listener: AgentListener<C>,
    private val timeSource: TimeSource,
    private val onListenerFailure: ListenerFailureBehavior,
    private val onListenerError: (Throwable) -> Unit,
) : AgentMiddleware<C> {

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
            // A timeout (the run `timeout` or a wrapper's withTimeout) cut this call off: it failed and
            // still counts. Plain cancellation is not a failure and is not recorded.
            if (e is TimeoutCancellationException) {
                val record = ModelCallRecord(request.step, start.elapsedNow(), null, null, 0, e, attemptsSince(attemptsBefore))
                deliverAfterFailure(e) { listener.onModelCall(record, context) }
            }
            throw e
        } catch (e: Exception) {
            val record = ModelCallRecord(request.step, start.elapsedNow(), null, null, 0, e, attemptsSince(attemptsBefore))
            deliverAfterFailure(e) { listener.onModelCall(record, context) }
            throw e
        }
        val record = ModelCallRecord(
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

    private suspend fun attemptsSince(before: Int): Int =
        ((currentCoroutineContext()[KaitRun]?.providerAttemptCount() ?: before) - before)
            .coerceAtLeast(1)

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val start = timeSource.markNow()
        val result = try {
            handler(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val record = ToolCallRecord(request.name, request.call.id, start.elapsedNow(), true, e)
            deliverAfterFailure(e) { listener.onToolCall(record, context) }
            throw e
        }
        val record = ToolCallRecord(request.name, request.call.id, start.elapsedNow(), result.isError, null)
        deliver { listener.onToolCall(record, context) }
        return result
    }

    override suspend fun afterAgent(
        state: AgentState,
        end: RunEnd,
        context: C,
    ): AgentState {
        deliver { listener.onRunEnd(RunSummary(state.step, state.usage, end), context) }
        return state
    }

    private suspend fun deliver(callback: suspend () -> Unit) {
        try {
            callback()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onListenerError(e)
            if (onListenerFailure == ListenerFailureBehavior.Throw) throw e
        }
    }

    private suspend fun deliverAfterFailure(failure: Throwable, deliver: suspend () -> Unit) {
        withContext(NonCancellable) {
            try {
                deliver()
            } catch (e: Exception) {
                if (e !== failure) {
                    failure.addSuppressed(e)
                    onListenerError(e)
                }
            }
        }
    }
}
