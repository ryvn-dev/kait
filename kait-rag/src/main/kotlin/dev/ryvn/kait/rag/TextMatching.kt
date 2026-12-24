package dev.ryvn.kait.rag

import java.text.Normalizer

/**
 * A text in the form in which a literal search compares it: one case, one form for letters that Unicode writes in
 * several ways, such as a ligature of a PDF, and one space for each run of white space.
 */
internal class FoldedText(original: String) {
    /** The compared form. */
    val text: String

    /** For each character of [text], where in the original the letter it comes from starts. */
    private val origins: IntArray

    init {
        val folded = StringBuilder(original.length)
        var origins = IntArray(original.length + 1)
        fun add(piece: String, origin: Int) {
            if (folded.length + piece.length > origins.size) origins = origins.copyOf((folded.length + piece.length) * 2)
            piece.indices.forEach { origins[folded.length + it] = origin }
            folded.append(piece)
        }
        var at = 0
        while (at < original.length) {
            val end = original.letterEnd(at)
            when {
                !original[at].isWhitespace() -> add(original.folded(at, end), at)
                folded.isEmpty() || folded.last() != ' ' -> add(" ", at)
            }
            at = end
        }
        text = folded.toString()
        this.origins = origins
    }

    /** Where in the original the first match of any of [terms], which are folded too, starts; null without a match. */
    fun firstMatch(terms: List<String>): Int? =
        terms.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()?.let { origins[it] }
}

/** The folded form of a term to look for; empty for a blank one. */
internal fun foldedTerm(term: String): String = FoldedText(term).text.trim()

/** The end of the character at [at] with the accents that follow it, which are one letter together. */
private fun String.letterEnd(at: Int): Int {
    var end = at + Character.charCount(codePointAt(at))
    while (end < length && isAccent(codePointAt(end))) end += Character.charCount(codePointAt(end))
    return end
}

private fun isAccent(point: Int): Boolean = point >= FIRST_ACCENT && when (Character.getType(point).toByte()) {
    Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
    else -> false
}

private fun String.folded(from: Int, end: Int): String {
    val letter = substring(from, end)
    if (letter.length == 1 && letter[0].code < FIRST_NOT_ASCII) return letter.lowercase()
    // Upper case first: it makes one of the letters that have two lower-case forms, and of ß and ss.
    return Normalizer.normalize(letter, Normalizer.Form.NFKC).uppercase().lowercase()
}

private const val FIRST_NOT_ASCII = 0x80
private const val FIRST_ACCENT = 0x300

/** What an excerpt shows of the text before the match. */
private const val LEAD_CHARS = 60

/**
 * At most [budget] characters in a JSON string of [text], around the first match of [terms], which are folded, or from
 * the start when none is there: an index of another kind can match what this comparison does not see.
 */
internal fun excerptOf(text: String, terms: List<String>, budget: Int): String {
    val match = FoldedText(text).firstMatch(terms) ?: 0
    val earliest = maxOf(0, match - minOf(LEAD_CHARS, budget / 4))
    val start = when (earliest) {
        0 -> 0
        else -> (earliest until match).firstOrNull { text[it - 1].isWhitespace() && !text[it].isWhitespace() } ?: match
    }
    val end = endWithin(text, start, budget - 2 * CUT.length)
    return (if (start > 0) CUT else "") + text.substring(start, end) + if (end < text.length) CUT else ""
}

private const val CUT = "…"
