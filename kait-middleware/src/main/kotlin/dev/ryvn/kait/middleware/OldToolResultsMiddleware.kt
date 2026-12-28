@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolsBuilder

/**
 * Experimental: sends the results of [tools] whole for the last [keepExchanges] exchanges only, and one line in place of each
 * older one. An exchange is a user message with everything up to the next one; the one the model is answering counts, so 1
 * keeps the results of the current question alone. For a conversation whose searches and reads would otherwise be sent again
 * with every later request:
 *
 * ```kotlin
 * tools { writeTool<Refund>("refund_order", ...) { ... } }                                          // results always whole
 * middleware { use(oldToolResultsMiddleware(keepExchanges = 5) { searchTools(index, ...) { ... } }) } // old results leave
 * ```
 *
 * - Only the request changes. The conversation that is stored, the run's messages and `sources()` keep every result.
 * - The call stays, with its arguments, and the line answers it: it says that the result is no longer shown and that the model
 *   can call the tool again.
 * - An error result stays as it is, and so does a result no longer than the line.
 * - A tool of [tools] is a tool of the agent like any other: its `allow` check, limits and every middleware apply.
 *
 * A write tool in [tools], or a [keepExchanges] under 1, fails with KAIT-E216 when this is called: the result of a write is how
 * the model knows that it was made, and without it the model could make it again.
 */
@ExperimentalKaitApi
public fun <C> oldToolResultsMiddleware(
    keepExchanges: Int,
    tools: ToolsBuilder<C>.() -> Unit,
): AgentMiddleware<C> = OldToolResultsMiddleware(keepExchanges, ToolsBuilder<C>().apply(tools).build())

internal class OldToolResultsMiddleware<C>(
    private val keepExchanges: Int,
    override val tools: List<Tool>,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

    private val names: Set<String> = tools.mapTo(mutableSetOf()) { it.name }

    init {
        if (keepExchanges < 1) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "oldToolResultsMiddleware got keepExchanges $keepExchanges, which would take away the results of the question the " +
                    "model is answering, so it was not built. Pass 1 or more; 1 keeps the results of the current question alone.",
            )
        }
        val writes = tools.filter { it.writes }.map { it.name }
        if (writes.isNotEmpty()) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "oldToolResultsMiddleware got ${writes.joinToString { "'$it'" }}, which can write, so it was not built: a model that " +
                    "no longer reads what a write did could make it again. Register writes in tools { } instead, where their results " +
                    "stay in every request; declare an imported tool that only reads as a read.",
            )
        }
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val messages = request.messages
        val cut = firstKept(request)
        if (messages.subList(0, cut).none(::leaves)) return handler(request)
        return handler(
            request.withMessages(
                messages.mapIndexed { index, message -> if (index < cut && leaves(message)) shortened(message as Message.ToolOutput) else message },
            ),
        )
    }

    private fun leaves(message: Message): Boolean =
        message is Message.ToolOutput && !message.isError && message.toolName in names &&
            (message.text.length > lineFor(message.toolName!!).length || message.parts.isNotEmpty())

    private fun shortened(output: Message.ToolOutput): Message.ToolOutput =
        output.withText(lineFor(output.toolName!!)).withParts(emptyList())

    /** The index of the user message that begins the oldest exchange to keep whole; 0 when there are no more than those. */
    private fun firstKept(request: ModelRequest): Int {
        val messages = request.messages
        var start = currentQuestion(request)
        var earlier = keepExchanges - 1
        while (earlier-- > 0 && start > 0) start = userMessageBefore(messages, start)
        return maxOf(start, 0)
    }

    /**
     * The index of the user message this run answers. The feedback of a `reask` and the request to repair a structured answer are
     * user messages too, so the last one can be a later one: the replies of this run, one a step, are counted back first. A
     * repair is no step of its own; it is the request that expects a schema and offers no tool.
     */
    private fun currentQuestion(request: ModelRequest): Int {
        val messages = request.messages
        val repairs = request.responseSchema != null && request.tools.isEmpty() && names.isNotEmpty()
        var at = messages.size
        repeat(request.step + if (repairs) 1 else 0) {
            at = (at - 1 downTo 0).firstOrNull { messages[it] is Message.Assistant } ?: return 0
        }
        return userMessageBefore(messages, at)
    }

    private fun userMessageBefore(messages: List<Message>, index: Int): Int =
        (index - 1 downTo 0).firstOrNull { messages[it] is Message.User } ?: -1

    private fun lineFor(tool: String): String =
        "[This call to '$tool' worked. Its result is from earlier in the conversation and is no longer shown. You can call '$tool' " +
            "again with the same arguments to get the result as it is now.]"
}
