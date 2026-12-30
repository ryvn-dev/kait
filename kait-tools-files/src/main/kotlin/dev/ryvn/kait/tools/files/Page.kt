package dev.ryvn.kait.tools.files

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Collects the lines from number [from] on until [maxLines] of them or [characters] are full, at least one. */
internal class Page(private val from: Long, private val maxLines: Int, characters: Int) {
    private val lines = mutableListOf<String>()
    private var room = characters
    private var passed = 0L
    private var more = false
    private var hasCut = false

    /** Takes the next line, which [text] gives when it is on this page, and which is [cut] or whole. False: read no further. */
    fun add(cut: Boolean = false, text: () -> String): Boolean {
        if (passed < from - 1) {
            passed++
            return true
        }
        val line = if (lines.size < maxLines) text() else null
        if (line == null || (lines.isNotEmpty() && line.length > room)) {
            more = true
            return false
        }
        lines += line
        passed++
        room -= line.length + 1
        hasCut = hasCut || cut
        return true
    }

    /** How to see more of a cut line on this page with the tool [search]; empty when none is cut. */
    fun cutLines(search: String): String = if (hasCut) {
        " Lines that were too long are cut where marked, so not all of the text is here. Do not say that something is not in it: " +
            "search for it with $search, which shows such a line around its first match."
    } else {
        ""
    }

    /**
     * What the page holds and how to go on, and then [leftOut], what it does not show. It comes first, so shortening the
     * text from its end cannot lose it. [mayHide] says whether what was left out may hold more of what was asked for.
     */
    fun status(one: String, many: String, fromName: String, leftOut: String = "", mayHide: Boolean = leftOut.isNotEmpty()): String {
        val span = "${many.replaceFirstChar(Char::uppercase)} $from to $passed"
        val all = leftOut.isEmpty()
        return when {
            lines.isEmpty() && from == 1L -> if (mayHide) {
                "It is not known whether there are $many: 0 in what was looked at, but not everything was. Do not say that there are none: " +
                    "say what was left out."
            } else {
                "0 $many."
            }
            lines.isEmpty() -> "0 $many from $one $from on: there are $passed."
            more -> "$span; more follow. For the next ones call again with the same arguments and $fromName = ${passed + 1}."
            from > 1 -> "$span, the last ones."
            passed == 1L -> if (all) "1 $one, all there is." else "1 $one."
            else -> if (all) "$passed $many, all there are." else "$passed $many."
        } + leftOut
    }

    fun lines(): String = lines.joinToString("") { "\n$it" }
}

/** [text] when it has at most [most] characters, or its part of that length around position [near], with the cut marked. */
internal fun cutLine(text: String, most: Int, near: Int = 0): String {
    if (text.length <= most) return text
    var start = if (near < most) 0 else minOf(near - most / 4, text.length - most)
    if (start > 0 && text[start].isLowSurrogate()) start++
    var end = minOf(start + most, text.length)
    if (end < text.length && text[end - 1].isHighSurrogate()) end--
    return (if (start > 0) "[cut]" else "") + text.substring(start, end) + "[cut, ${text.length} characters]"
}

/** [name] as JSON text, so that nothing in it can end the quotes, cut when it is long. */
internal fun quoted(name: String): String = encoded(if (name.length > MAX_QUOTED) name.take(MAX_QUOTED).trimEnd(Char::isHighSurrogate) + "..." else name)

internal fun quoted(names: List<String>): String = quoted(names.joinToString("/"))

private const val MAX_QUOTED = 200

/** [values] as one JSON array. */
internal fun row(vararg values: Any?): String = values.joinToString(",", "[", "]", transform = ::encoded)

private fun encoded(value: Any?): String = when (value) {
    null -> JsonNull
    is Number -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}.toString()
