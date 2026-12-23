@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi

/**
 * Experimental: a part of a document with one place a reader can look up, such as a page. Kait does not read files:
 * the application extracts the text, page by page for a PDF. A plain class: changed copies come from the `with`
 * functions.
 */
@ExperimentalKaitApi
public class DocumentPart(
    /** The text of the part; a blank part, such as an empty page, gives no passages. */
    public val text: String,
    /** Its place, such as `page 4`; null names the range of characters, in a document of one part only. */
    public val locator: String? = null,
) {
    /** Returns a copy with [text] replaced. */
    public fun withText(text: String): DocumentPart = DocumentPart(text, locator)

    /** Returns a copy with [locator] replaced. */
    public fun withLocator(locator: String?): DocumentPart = DocumentPart(text, locator)

    override fun equals(other: Any?): Boolean = other is DocumentPart && text == other.text && locator == other.locator

    override fun hashCode(): Int = listOf(text, locator).hashCode()

    override fun toString(): String = "DocumentPart(text=$text, locator=$locator)"
}

/**
 * Experimental: splits a document into passages to index, each of at most [maxChars] characters and never across two
 * [parts]. A split falls at a paragraph, else a line, a sentence or a word, in the second half of the piece, and the
 * next passage repeats about [overlapChars] characters, so that a sentence at a split is whole in one of them. Sizes
 * are in characters, not tokens.
 *
 * The id is `documentId#position-hash`, with a hash of the text and the scope: the same document gives the same ids
 * again, and a passage whose text or position changed gets a new one. Several parts without locators, an overlap of
 * half of [maxChars] or more, and a [documentId] over 200 characters are refused with [IllegalArgumentException].
 */
@ExperimentalKaitApi
public fun chunkPassages(
    documentId: String,
    parts: List<DocumentPart>,
    scope: SearchScope,
    maxChars: Int = DEFAULT_CHUNK_CHARS,
    overlapChars: Int = DEFAULT_OVERLAP_CHARS,
): List<Passage> {
    requireChunkSizes(maxChars, overlapChars)
    require(documentId.isNotBlank() && documentId.length <= MAX_DOCUMENT_ID_CHARS) {
        "A documentId must be 1 to $MAX_DOCUMENT_ID_CHARS characters and not blank; this one has ${documentId.length}."
    }
    require(parts.size <= 1 || parts.all { it.locator != null }) {
        "Document '$documentId' has ${parts.size} parts and some have no locator, so a citation could not say where. " +
            "Give each part its place, for example DocumentPart(text, \"page 4\")."
    }
    val pieces = parts.flatMap { part ->
        chunkRanges(part.text, maxChars, overlapChars).map { range ->
            part.text.substring(range) to (part.locator ?: "characters ${range.first + 1}-${range.last + 1}")
        }
    }
    return pieces.mapIndexed { position, (text, locator) ->
        val hash = digest(text, *scope.canonical()).take(12)
        Passage("$documentId#$position-$hash", documentId, locator, text, scope)
    }
}

internal const val DEFAULT_CHUNK_CHARS = 1_000
internal const val DEFAULT_OVERLAP_CHARS = 150
private const val MAX_DOCUMENT_ID_CHARS = 200
private const val MIN_CHUNK_CHARS = 20

internal fun requireChunkSizes(maxChars: Int, overlapChars: Int) {
    require(maxChars >= MIN_CHUNK_CHARS) {
        "A passage of at most $maxChars characters is too small; use $MIN_CHUNK_CHARS or more."
    }
    require(overlapChars >= 0 && overlapChars < maxChars / 2) {
        "An overlap of $overlapChars characters does not fit passages of $maxChars; use 0 to ${maxChars / 2 - 1}."
    }
}

/** The ranges of [text] that become passages, without the white space around them. */
private fun chunkRanges(text: String, maxChars: Int, overlapChars: Int): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    var start = text.skipSpace(0)
    while (start < text.length) {
        val end = splitPoint(text, start, maxChars)
        var last = end - 1
        while (last > start && text[last].isWhitespace()) last--
        ranges += start..last
        if (text.skipSpace(end) >= text.length) break
        start = nextStart(text, start, end, overlapChars)
    }
    return ranges
}

private fun String.skipSpace(from: Int): Int = (from until length).firstOrNull { !this[it].isWhitespace() } ?: length

private fun splitPoint(text: String, start: Int, maxChars: Int): Int {
    val limit = start + maxChars
    if (limit >= text.length) return text.length
    val earliest = start + maxChars / 2
    fun lastSplit(isSplit: (Int) -> Boolean): Int? = (limit downTo earliest + 1).firstOrNull(isSplit)
    return lastSplit { text[it - 1] == '\n' && text[it - 2] == '\n' }
        ?: lastSplit { text[it - 1] == '\n' }
        ?: lastSplit { text[it - 1] in "。！？" || (text[it - 1].isWhitespace() && text[it - 2] in ".!?") }
        ?: lastSplit { text[it - 1].isWhitespace() }
        ?: text.notInsidePair(limit)
}

/** Where the next passage starts: about [overlapChars] before [end], at the start of a word if one is there. */
private fun nextStart(text: String, start: Int, end: Int, overlapChars: Int): Int {
    val earliest = text.notInsidePair(end - overlapChars)
    val word = (earliest until end).firstOrNull { text[it - 1].isWhitespace() && !text[it].isWhitespace() }
    return text.skipSpace(maxOf(word ?: earliest, start + 1))
}

/** [index], or one before it when it would split a surrogate pair. */
private fun String.notInsidePair(index: Int): Int =
    if (index in 1 until length && this[index].isLowSurrogate() && this[index - 1].isHighSurrogate()) index - 1 else index
