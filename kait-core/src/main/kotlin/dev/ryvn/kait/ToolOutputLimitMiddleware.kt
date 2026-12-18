package dev.ryvn.kait

public enum class ToolOutputOverflow { TRUNCATE, ERROR_RESULT }

public fun <C> toolOutputLimitMiddleware(
    maxChars: Int,
    perTool: Map<String, Int> = emptyMap(),
    onOverflow: ToolOutputOverflow = ToolOutputOverflow.TRUNCATE,
): AgentMiddleware<C> = ToolOutputLimitMiddleware(maxChars, perTool.toMap(), onOverflow)

internal class ToolOutputLimitMiddleware<C>(
    private val maxChars: Int,
    private val perTool: Map<String, Int>,
    private val onOverflow: ToolOutputOverflow,
) : AgentMiddleware<C> {
    init {
        require(maxChars > 0) { "maxChars must be positive." }
        val invalid = perTool.filterValues { it <= 0 }.keys
        require(invalid.isEmpty()) { "perTool limits must be positive; fix: ${invalid.joinToString()}." }
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val result = handler(request)
        val limit = perTool[request.name] ?: maxChars
        val size = result.text.length
        if (size <= limit) return result
        if (result.isError || onOverflow == ToolOutputOverflow.TRUNCATE) {
            return result.copy(text = truncate(result.text, limit))
        }
        return ToolResult(
            result.toolCallId,
            "Error: tool '${request.name}' returned $size characters, over the limit of $limit. " +
                "Call it again with a narrower request.",
            isError = true,
        )
    }

    private fun truncate(text: String, limit: Int): String {
        val end = if (text[limit - 1].isHighSurrogate()) limit - 1 else limit
        return text.substring(0, end) +
            "\n\n[Output truncated: the tool returned ${text.length} characters and only the first $end " +
            "are shown. Narrow the request to see the rest.]"
    }
}
