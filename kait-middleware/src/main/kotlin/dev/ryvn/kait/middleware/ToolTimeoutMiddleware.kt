package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** What [toolTimeoutMiddleware] does on timeout: `ErrorResult` returns an error result to the model, `Throw` throws `ToolTimeoutException`. */
public enum class ToolTimeoutBehavior { ErrorResult, Throw }

/**
 * Bounds each tool call by [timeout] ([perTool] overrides by tool name), defaulting to an error result the model can
 * react to; `Duration.INFINITE` sets no bound, and a timeout that is not positive throws IllegalArgumentException.
 * A timed-out write may still have taken effect, so its outcome is `Unknown`: [ToolTimeoutBehavior.ErrorResult]
 * returns an error result with outcome [ToolCallOutcome.Unknown] that names the intent, and
 * [ToolTimeoutBehavior.Throw] throws [UnknownToolOutcomeException] (KAIT-E123) caused by [ToolTimeoutException]. A
 * timed-out read fails, or throws [ToolTimeoutException] (KAIT-E113).
 */
public fun <C> toolTimeoutMiddleware(
    timeout: Duration,
    perTool: Map<String, Duration> = emptyMap(),
    onTimeout: ToolTimeoutBehavior = ToolTimeoutBehavior.ErrorResult,
): AgentMiddleware<C> = ToolTimeoutMiddleware(timeout, perTool.toMap(), onTimeout)

internal class ToolTimeoutMiddleware<C>(
    private val timeout: Duration,
    private val perTool: Map<String, Duration>,
    private val onTimeout: ToolTimeoutBehavior,
) : AgentMiddleware<C> {
    init {
        require(timeout.isPositive()) { "timeout must be positive." }
        val invalid = perTool.filterValues { !it.isPositive() }.keys
        require(invalid.isEmpty()) { "perTool timeouts must be positive; fix: ${invalid.joinToString()}." }
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val limit = perTool[request.name] ?: timeout
        return withTimeoutOrNull(limit) { handler(request) } ?: when (onTimeout) {
            ToolTimeoutBehavior.ErrorResult -> if (request.tool.writes) {
                ToolResult(
                    request.call.id,
                    "Error: tool '${request.name}' timed out after $limit and its " +
                        "outcome is unknown for intent '${request.idempotencyKey}'. " +
                        "Do not retry under a new identity; reconcile that intent first.",
                    isError = true,
                )
                    .withOutcome(ToolCallOutcome.Unknown)
            } else {
                ToolResult(
                    request.call.id,
                    "Error: tool '${request.name}' timed out after $limit.",
                    isError = true,
                )
            }
            ToolTimeoutBehavior.Throw -> if (request.tool.writes) {
                throw UnknownToolOutcomeException(
                    request.name, request.idempotencyKey,
                    cause = ToolTimeoutException(request.name, limit),
                )
            } else {
                throw ToolTimeoutException(request.name, limit)
            }
        }
    }
}
