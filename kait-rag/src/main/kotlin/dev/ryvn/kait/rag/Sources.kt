@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Experimental: a citable passage that a tool of [searchTools] returned to the model, whole or as an excerpt. What the
 * answer claims is a [Citation].
 */
@ExperimentalKaitApi
@Serializable
public class Source internal constructor(
    /** Id of the passage. */
    public val passageId: String,
    /** Id of its document. */
    public val documentId: String,
    /** Where in the document. */
    public val locator: String,
    /** [Passage.contentHash] of the passage when the tool returned it; another hash today means the text changed since. */
    public val contentHash: String,
) {
    override fun equals(other: Any?): Boolean =
        other is Source &&
            passageId == other.passageId &&
            documentId == other.documentId &&
            locator == other.locator &&
            contentHash == other.contentHash

    override fun hashCode(): Int = listOf(passageId, documentId, locator, contentHash).hashCode()

    override fun toString(): String =
        "Source(passageId=$passageId, documentId=$documentId, locator=$locator, contentHash=$contentHash)"
}

/**
 * Experimental: a passage that the answer claims to rest on, as the model wrote it. Use it as a field of a typed
 * answer, such as `class Answer(val text: String, val citations: List<Citation>)`, and check it with
 * [citationsWithoutSource]. A plain class: changed copies come from the `with` functions.
 */
@ExperimentalKaitApi
@Serializable
public class Citation(
    /** Id of the passage. */
    @Description("Id of the passage, exactly as the search tool returned it.")
    public val passageId: String,
    /** Where in the document the answer says the passage is. */
    @Description("Locator of that passage, exactly as the search tool returned it.")
    public val locator: String,
) {
    /** Returns a copy with [passageId] replaced. */
    public fun withPassageId(passageId: String): Citation = Citation(passageId, locator)

    /** Returns a copy with [locator] replaced. */
    public fun withLocator(locator: String): Citation = Citation(passageId, locator)

    override fun equals(other: Any?): Boolean =
        other is Citation && passageId == other.passageId && locator == other.locator

    override fun hashCode(): Int = listOf(passageId, locator).hashCode()

    override fun toString(): String = "Citation(passageId=$passageId, locator=$locator)"
}

/**
 * Experimental: what the tools of [searchTools] returned to the model in this run, each source once, in the order it
 * came: what the ranked and the exact search found, and what was read by id or by place. Turns of the conversation
 * before this run do not count. Pass [toolNames] when you gave the tools other names.
 * See the function on a message list for what is not in it.
 */
@ExperimentalKaitApi
public fun AgentResult.sources(toolNames: Set<String> = DEFAULT_TOOL_NAMES): List<Source> = messages.sources(runId, toolNames)

/**
 * Experimental: what the tools of [searchTools] returned to the model in the run [runId], read from a conversation's
 * messages: after `invokeStructured`, `history.load(conversationId).sources(answer.runId)`. A null [runId] takes every
 * run in the list, for an answer that may rest on what an earlier turn found.
 *
 * Error results have no sources, and a passage that is not [Passage.citable] is none. A result that is no longer in the
 * messages, because a summary replaced it, or that a child agent's tools returned, is not found, so a citation of it is
 * reported as having no source. A result that was cut, by an output limit below the `maxChars` of [searchTools], throws
 * [IllegalStateException].
 */
@ExperimentalKaitApi
public fun List<Message>.sources(runId: String?, toolNames: Set<String> = DEFAULT_TOOL_NAMES): List<Source> {
    val head = headOf(if (runId == null) "[0-9a-f]*" else runMark(runId))
    return filterIsInstance<Message.ToolOutput>()
        .filter { !it.isError && it.toolName in toolNames && head.matchesAt(it.text, 0) }
        .flatMap { output -> decode(output).passages.filter { it.citable }.map { Source(it.id, it.document, it.locator, it.hash) } }
        .distinct()
}

/**
 * Experimental: the [citations] whose passage id and locator are not those of any of [sources]; empty when every
 * citation names a source. Case and surrounding spaces of a locator do not matter. A citation of a note, a passage
 * that is not [Passage.citable], is among them.
 *
 * It does not check that the passage supports the sentence it is cited for, and an answer with no citations has none
 * to report: check for that yourself when an answer must cite.
 */
@ExperimentalKaitApi
public fun citationsWithoutSource(citations: Iterable<Citation>, sources: Iterable<Source>): List<Citation> {
    val returned = sources.mapTo(HashSet()) { it.passageId to it.locator.trim().lowercase() }
    return citations.filterNot { (it.passageId.trim() to it.locator.trim().lowercase()) in returned }
}

internal val DEFAULT_TOOL_NAMES: Set<String> =
    setOf(DEFAULT_SEARCH_NAME, DEFAULT_READ_NAME, DEFAULT_FIND_NAME, DEFAULT_READ_AT_NAME)

/** How a result with passages starts, of a run whose mark, a hex number, matches [mark]. */
private fun headOf(mark: String) = Regex("""\{"run":"$mark",("found":"[^"\\]*",)?"passages":\[""")

private fun decode(output: Message.ToolOutput): PassagesResult = try {
    Json.decodeFromString(PassagesResult.serializer(), output.text)
} catch (e: SerializationException) {
    throw IllegalStateException(
        "The result of tool '${output.toolName}' was cut after the search returned it (${output.text.length} characters " +
            "are left), so its sources cannot be read. Give the tool a limit above the maxChars of searchTools: set " +
            "maxToolOutputChars of the agent above it, and a toolOutputLimitMiddleware for example with " +
            "perTool = mapOf(\"${output.toolName}\" to 10_000).",
        e,
    )
}
