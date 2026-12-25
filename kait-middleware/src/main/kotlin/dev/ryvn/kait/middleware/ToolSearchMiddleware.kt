@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable

/**
 * Experimental: keeps [searchable] tools out of the model's list until the model finds them with one search tool, [name]. For an
 * agent with many tools, its own or imported over MCP:
 *
 * ```kotlin
 * tools { readTool<OrderId>("get_order", "Reads one order") { ... } } // always in the list
 * middleware { use(toolSearchMiddleware { addAll(imported) }) }       // found by search
 * ```
 *
 * A tool that a search found is in the list from the next model call on, for as long as the search result is among the messages
 * the model reads: over a pause, a restart in another process and the later turns of a conversation, until history is trimmed or
 * summarized. Then the model has to search again.
 *
 * - A searchable tool is a tool of the agent like any other. Its `allow` check, `restrictTools`, approval, limits and every
 *   middleware apply to a call as they would without a search, and the manifest lists it. Only what is in [searchable] can be found.
 * - A call to a searchable tool that is not in the list does not run. The model reads an error that names the tools it can
 *   call, the search tool among them.
 * - A result holds at most [maxResults] tools, best match first by [matcher]. No match is a normal result that says so; when
 *   [matcher] fails, the call is an error result that says the search failed.
 * - A middleware that hides a tool from the model keeps it hidden: a search never adds to a request what is not in it.
 *
 * Without any tool in [searchable] the agent gets no search tool. A [maxResults] under 1, or a tool in [searchable] with the
 * [name] of the search tool, fails with KAIT-E216 when the agent is built. Use one for each agent.
 */
@ExperimentalKaitApi
public fun <C> toolSearchMiddleware(
    maxResults: Int = 5,
    matcher: ToolMatcher = ToolMatcher.Keywords,
    name: String = "search_tools",
    searchable: ToolsBuilder<C>.() -> Unit,
): AgentMiddleware<C> = ToolSearchMiddleware(maxResults, matcher, name, searchable)

private const val SEARCH_DESCRIPTION =
    "Finds tools that are not in your list. You have more tools than your list shows: search here before you say that you " +
        "cannot do something, and when you want to call a tool that is not in your list. The tools it finds are in your list " +
        "from your next reply on; call them then. No match means that no tool fits these words. An error means that the search " +
        "failed and says nothing about the tools."

/** The most characters of a tool's description in a search result; the whole one comes with the tool. */
private const val DESCRIPTION_CHARS = 150

@Serializable
internal class ToolQuery(
    @Description("What the tool should do, in a few words, such as \"refund order\".")
    val query: String,
)

internal class ToolSearchMiddleware<C>(
    private val maxResults: Int,
    private val matcher: ToolMatcher,
    private val name: String,
    searchable: ToolsBuilder<C>.() -> Unit,
) : AgentMiddleware<C> {
    private val group: List<Tool>
    private val groupNames: Set<String>

    override val tools: List<Tool>
    override val runsAfterAgent: Boolean = false

    init {
        if (maxResults < 1) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "toolSearchMiddleware got maxResults $maxResults, so no search could find a tool and the agent was not built. Pass " +
                    "1 or more.",
            )
        }
        val all = ToolsBuilder<C>().apply {
            readTool<ToolQuery>(name, SEARCH_DESCRIPTION) { search(it.query) }
            searchable()
        }.build()
        group = all.drop(1)
        groupNames = group.mapTo(mutableSetOf()) { it.name }
        tools = if (group.isEmpty()) emptyList() else all
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val found = request.messages.filterIsInstance<Message.ToolOutput>()
            .filter { it.toolName == name && !it.isError }
            .flatMapTo(mutableSetOf()) { namesIn(it.text) }
        return handler(request.withTools(request.tools.filter { it.name !in groupNames || it.name in found }))
    }

    private suspend fun search(query: String): String {
        if (query.isBlank()) throw ToolException(name, "The query is blank, so nothing was searched. Pass words for what the tool should do.")
        val matches = try {
            matcher.match(query, group).distinct().onEach(::requireInGroup)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw ToolException(
                name,
                "The search failed, so it is not known whether a tool fits. Search once more, or go on with the tools in your list.",
                e,
            )
        }
        if (matches.isEmpty()) {
            return "No tool matched these words. Before you tell the user that you cannot do it, call $name once more yourself " +
                "with other words for the same thing; when that finds nothing either, there is no tool for it."
        }
        val more = if (matches.size > maxResults) "\n\nMore tools matched. Search with more exact words to see others." else ""
        return "These tools are in your list from your next reply on:\n" + matches.take(maxResults).joinToString("\n", transform = ::line) + more
    }

    /** One tool of a result. [namesIn] reads it back, so a description stays on the line of its tool. */
    private fun line(tool: Tool): String {
        val description = tool.description.replace(whitespace, " ").trim()
        val shown = if (description.length <= DESCRIPTION_CHARS) description else description.take(DESCRIPTION_CHARS - 1).trimEnd(Char::isHighSurrogate) + "…"
        return "${tool.name}: $shown"
    }

    /** The tools of the group that a search result names, as the model read it: what was cut from the text was not found. */
    private fun namesIn(result: String): List<String> = result.lines().map { it.substringBefore(':') }.filter { it in groupNames }

    private fun requireInGroup(tool: Tool) {
        if (tool in group) return
        throw KaitConfigurationException(
            "KAIT-E262",
            "The ToolMatcher of toolSearchMiddleware returned tool '${tool.name}', which is not one of the tools it was given, so the " +
                "search failed and found nothing. Return only tools from the list that match gets.",
        )
    }

    private companion object {
        val whitespace = Regex("""[\s\p{Z}\p{Cc}]+""")
    }
}
