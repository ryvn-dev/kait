@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult

/**
 * What [toolOutputLimitMiddleware] does with a read tool's over-limit success output: `Truncate` shortens it with a
 * notice, `ErrorResult` replaces it with an error result. A write's output is never turned into an error.
 */
public enum class ToolOutputOverflow { Truncate, ErrorResult }

/**
 * Caps tool result text at [maxChars] characters ([perTool] overrides by tool name; all limits must be positive);
 * error results are always truncated, and the truncation notice can push text past the limit. A write tool whose
 * call completed stays successful in both modes: its text is truncated (`Truncate`) or replaced (`ErrorResult`) by a
 * notice that the write completed and its output was too large, never an invitation to call it again.
 *
 * An agent cuts at `maxToolOutputChars` without this, 80,000 by default, and its model can read on in what was cut. Add
 * this for a smaller limit, one per tool, or an error result; the model cannot read on in what this one cut.
 */
public fun <C> toolOutputLimitMiddleware(
    maxChars: Int,
    perTool: Map<String, Int> = emptyMap(),
    onOverflow: ToolOutputOverflow = ToolOutputOverflow.Truncate,
): AgentMiddleware<C> = ToolOutputLimitMiddleware(maxChars, perTool.toMap(), onOverflow)

internal class ToolOutputLimitMiddleware<C>(
    private val maxChars: Int,
    private val perTool: Map<String, Int>,
    private val onOverflow: ToolOutputOverflow,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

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
        val writes = request.tool.writes
        if (writes && !result.isError) {
            return result.withText(
                if (onOverflow == ToolOutputOverflow.Truncate) {
                    val (kept, end) = head(result.text, limit)
                    kept + "\n\n[Output truncated: the write completed; its output has $size characters and only the " +
                        "first $end are shown. Do not call it again to see the rest.]"
                } else {
                    "Tool '${request.name}' completed its write, but its output of $size characters is over the " +
                        "limit of $limit and is not shown. Do not call it again to see the output."
                },
            )
        }
        if (result.isError || onOverflow == ToolOutputOverflow.Truncate) {
            val (kept, end) = head(result.text, limit)
            if (!writes && !result.isError) {
                return result.withText(
                    kept + "\n\n[This output is not whole: the tool returned $size characters and only the first $end are shown, " +
                        "so its end is missing. Before you answer, call '${request.name}' again yourself with arguments that " +
                        "return less.]",
                )
            }
            val advice = if (writes) "" else " Narrow the request to see the rest."
            return result.withText(
                kept + "\n\n[Output truncated: the tool returned $size characters and only the first $end are shown.$advice]",
            )
        }
        val error = "Error: tool '${request.name}' returned $size characters, over the limit of $limit. " +
            "Call it again yourself with arguments that make it return less, such as a smaller range: the same request returns " +
            "too much again."
        // The model gets the error alone; what the tool returned for the application stays.
        return result.withContent(result.content.withText(error).withParts(emptyList()).withNext(null)).withIsError(true)
    }

    private fun head(text: String, limit: Int): Pair<String, Int> {
        val end = if (text[limit - 1].isHighSurrogate()) limit - 1 else limit
        return text.substring(0, end) to end
    }
}
