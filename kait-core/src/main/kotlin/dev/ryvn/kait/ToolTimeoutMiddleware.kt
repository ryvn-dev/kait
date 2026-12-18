package dev.ryvn.kait

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

public enum class ToolTimeoutBehavior { ERROR_RESULT, THROW }

public class ToolTimeoutException(
    public val toolName: String,
    public val timeout: Duration,
) : KaitException(
    "Tool '$toolName' did not finish within $timeout. Make the tool faster or give it more time " +
        "with toolTimeoutMiddleware(perTool = mapOf(\"$toolName\" to ...)).",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E113",
)

public fun <C> toolTimeoutMiddleware(
    timeout: Duration,
    perTool: Map<String, Duration> = emptyMap(),
    onTimeout: ToolTimeoutBehavior = ToolTimeoutBehavior.ERROR_RESULT,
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
            ToolTimeoutBehavior.ERROR_RESULT -> ToolResult(
                request.call.id,
                "Error: tool '${request.name}' timed out after $limit.",
                isError = true,
            )
            ToolTimeoutBehavior.THROW -> throw ToolTimeoutException(request.name, limit)
        }
    }
}
