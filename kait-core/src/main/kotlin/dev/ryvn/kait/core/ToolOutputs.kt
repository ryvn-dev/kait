@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.NextToolCall
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolResult
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The text of a tool call's result that the output limit cut: [length] is how many characters the tool returned. [text] is
 * what is kept of them, null where only the store has it.
 */
internal class FullText(val length: Int, val text: String?)

/** What a tool call ended with: its [result] as the model reads it, and the [full] text when the output limit cut that. */
internal class ToolEnd(val result: ToolResult, val full: FullText? = null) {
    /** Whether a message alone would lose some of it, so that a turn keeps it in a step, for a read too. */
    val needsStep: Boolean get() = full != null || result.content.artifacts.isNotEmpty()

    /** Whether its step holds more than the text the model reads. */
    val holdsMore: Boolean get() = needsStep || result.content.parts.isNotEmpty() || result.content.next != null
}

/**
 * Makes what the model reads of a tool's result: the text up to [limit] characters, null for no limit, and one sentence
 * that says how to read on. With [readable], the rest of a text it cut is read with the tool [READ_TOOL_OUTPUT].
 */
internal class ToolOutputLimit(private val limit: Int?, private val readable: Boolean) {
    /** The end of the call at [at], whose tool returned [result]. */
    fun fit(result: ToolResult, at: CallPosition): ToolEnd {
        val content = result.content
        val whole = content.text.followedBy(content.next?.let { "[There is more. ${readOn(it)}]" })
        if (limit == null || content.text.length <= limit) return ToolEnd(result.withText(whole))
        val shown = content.text.head(limit)
        // Where the end of the text is not kept, the tool's own way on would leave out what is missing.
        val full = FullText(content.text.length, storable(if (whole.length <= MAX_KEPT_CHARS) whole else content.text.head(MAX_KEPT_CHARS)))
        val cut = "Cut: the tool returned ${content.text.length} characters and only the first ${shown.length} are shown."
        if (!readable) {
            val next = content.next?.let { " There is more. ${readOn(it)}" }.orEmpty()
            return ToolEnd(result.withText(shown.followedBy("[$cut$next]")), full)
        }
        val next = nextPage(turnStepId(at.step, at.index), shown.length)
        val text = shown.followedBy("[$cut To read on in this turn, ${callOf(next)}.]")
        return ToolEnd(result.withContent(content.withText(text).withNext(next)), full)
    }
}

/** Name of the tool a run offers once it cut an output, which reads on in it. */
internal const val READ_TOOL_OUTPUT: String = "read_tool_output"

/** The most characters of one cut output that are kept, the bound the arguments of a tool call have. */
internal const val MAX_KEPT_CHARS: Int = 1_048_576

/** The call that reads on in the cut output of the call with step id [output], at character [from]. */
internal fun nextPage(output: String, from: Int): NextToolCall = NextToolCall(
    READ_TOOL_OUTPUT,
    buildJsonObject {
        put("output", JsonPrimitive(output))
        put("from", from)
    },
)

private fun readOn(next: NextToolCall): String = "To read on, ${callOf(next)}."

private fun callOf(next: NextToolCall): String = "call '${next.toolName}' with ${next.arguments}"

private fun String.followedBy(sentence: String?): String = when {
    sentence == null -> this
    isEmpty() -> sentence
    else -> "$this\n\n$sentence"
}

/** The first [chars] characters of this text, one less where the last would be half of a character. */
internal fun String.head(chars: Int): String = when {
    length <= chars -> this
    chars > 0 && this[chars - 1].isHighSurrogate() -> substring(0, chars - 1)
    else -> substring(0, chars)
}

/** [text] as every store can keep it in a text column: U+FFFD for a NUL and for half of a character. */
private fun storable(text: String): String {
    fun broken(i: Int): Boolean = when {
        text[i] == '\u0000' -> true
        text[i].isHighSurrogate() -> i + 1 == text.length || !text[i + 1].isLowSurrogate()
        text[i].isLowSurrogate() -> i == 0 || !text[i - 1].isHighSurrogate()
        else -> false
    }
    if (text.indices.none(::broken)) return text
    return String(CharArray(text.length) { if (broken(it)) '\uFFFD' else text[it] })
}
