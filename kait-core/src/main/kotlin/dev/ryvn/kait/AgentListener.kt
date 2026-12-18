package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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
)

public enum class ListenerFailureBehavior { CONTINUE, THROW }

public fun <C> listenerMiddleware(
    listener: AgentListener<C>,
    timeSource: TimeSource = TimeSource.Monotonic,
    onListenerFailure: ListenerFailureBehavior = ListenerFailureBehavior.CONTINUE,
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
        val response = try {
            handler(request)
        } catch (e: Exception) {
            val record = ModelCallRecord(request.step, start.elapsedNow(), null, null, 0, e)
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
        )
        deliver { listener.onModelCall(record, context) }
        return response
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val start = timeSource.markNow()
        val result = try {
            handler(request)
        } catch (e: Exception) {
            val record = ToolCallRecord(request.name, request.call.id, start.elapsedNow(), true, e)
            deliverAfterFailure(e) { listener.onToolCall(record, context) }
            throw e
        }
        val record = ToolCallRecord(request.name, request.call.id, start.elapsedNow(), result.isError, null)
        deliver { listener.onToolCall(record, context) }
        return result
    }

    override suspend fun afterAgent(state: AgentState, context: C): AgentState {
        deliver { listener.onRunEnd(RunSummary(state.step, state.usage), context) }
        return state
    }

    private suspend fun deliver(callback: suspend () -> Unit) {
        try {
            callback()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onListenerError(e)
            if (onListenerFailure == ListenerFailureBehavior.THROW) throw e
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
