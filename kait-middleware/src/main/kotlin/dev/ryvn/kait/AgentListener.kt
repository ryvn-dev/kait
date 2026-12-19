package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeSource

public interface AgentListener<in C> {
    public suspend fun onRunStart(context: C) {}

    public suspend fun onModelCall(call: ModelCallRecord, context: C) {}

    public suspend fun onToolCall(call: ToolCallRecord, context: C) {}

    public suspend fun onRunEnd(run: RunSummary, context: C) {}
}

public data class ModelCallRecord(
    public val step: Int,
    public val duration: Duration,
    public val usage: Usage?,
    public val finishReason: FinishReason?,
    public val toolCallCount: Int,
    public val error: Throwable?,
    public val attempts: Int = 1,
)

public data class ToolCallRecord(
    public val name: String,
    public val toolCallId: String,
    public val duration: Duration,
    public val isError: Boolean,
    public val error: Throwable?,
)

public data class RunSummary(
    public val steps: Int,
    public val usage: Usage,
    public val end: RunEnd = RunEnd.Completed(
        AgentResult("", emptyList(), usage, FinishReason.Stop),
    ),
)

public enum class ListenerFailureBehavior { Continue, Throw }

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
