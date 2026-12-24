@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Below this a cut passage says nothing, and a cut could stop advancing. */
private const val MIN_TEXT_CHARS = 40

/** The most an excerpt of a text search takes. */
private const val MAX_EXCERPT_CHARS = 240

/**
 * The text of a tool result with passages, which [sources] reads back. [run] comes first, so that a cut result still shows
 * which run it is from; [found], of a text search, says how many passages match.
 */
@Serializable
internal class PassagesResult(
    val run: String,
    val found: String? = null,
    val passages: List<PassageResult>,
    val next: String? = null,
    val note: String? = null,
)

@Serializable
internal class PassageResult(
    val id: String,
    val document: String,
    val locator: String,
    val hash: String,
    val text: String? = null,
    val excerpt: String? = null,
    val nextFrom: Int? = null,
    val citable: Boolean = true,
)

@Serializable
internal class DocumentsResult(val documents: List<DocumentResult>, val next: String? = null, val note: String? = null)

@Serializable
internal class DocumentResult(val id: String, val name: String? = null, val passages: Int, val first: String? = null)

/** A mark of the run that is not its id: a run id can be the application's, and the model reads this. */
internal fun runMark(runId: String): String = if (runId.isEmpty()) "" else digest(runId).take(12)

internal suspend fun currentRunMark(): String = runMark(currentCoroutineContext()[KaitRun]?.runId.orEmpty())

/** Every passage of the result, cut where [maxChars] is not enough for all of its text. */
internal suspend fun renderPassages(passages: List<Passage>, from: Int, next: String?, note: String?, maxChars: Int): String {
    val run = currentRunMark()
    fun encode(texts: List<PassageResult>) =
        Json.encodeToString(PassagesResult.serializer(), PassagesResult(run, passages = texts, next = next, note = note))

    var left = maxChars - encode(passages.map { it.result("", nextFrom = it.text.length) }).length
    check(left >= passages.size * MIN_TEXT_CHARS) {
        "The ids and locators of ${passages.size} passages leave no room for their text in maxChars = $maxChars. " +
            "Raise maxChars, lower limit, or index shorter ids."
    }
    val starts = passages.map { if (from > 0 && it.text[from].isLowSurrogate()) from - 1 else from }
    val ends = IntArray(passages.size)
    // Shortest first, so that what a short passage leaves over goes to the longer ones.
    passages.indices.sortedBy { passages[it].text.length }.forEachIndexed { done, i ->
        val text = passages[i].text
        ends[i] = endWithin(text, starts[i], left / (passages.size - done))
        left -= (starts[i] until ends[i]).sumOf { encodedChars(text[it]) }
    }
    return encode(
        passages.mapIndexed { i, passage ->
            passage.result(passage.text.substring(starts[i], ends[i]), nextFrom = ends[i].takeIf { it < passage.text.length })
        },
    )
}

private fun Passage.result(text: String, nextFrom: Int?) =
    PassageResult(id, documentId, locator, contentHash, text, excerpt = null, nextFrom, citable)

/**
 * The passages of one place, whole and in their order, as many as [maxChars] holds, or the first one cut when not even
 * that fits. [note] says how to read on; it gets the passages left out and whether the one shown is cut.
 */
internal suspend fun renderPlace(passages: List<Passage>, maxChars: Int, note: (List<Passage>, Boolean) -> String?): String {
    val run = currentRunMark()
    for (shown in passages.size downTo 1) {
        val whole = passages.take(shown).map { it.result(it.text, nextFrom = null) }
        val result = PassagesResult(run, passages = whole, note = note(passages.drop(shown), false))
        Json.encodeToString(PassagesResult.serializer(), result).takeIf { it.length <= maxChars }?.let { return it }
    }
    return renderPassages(passages.take(1), from = 0, next = null, note(passages.drop(1), true), maxChars)
}

/**
 * The hits of a text search for [terms], each with an excerpt around its first match; a note keeps its text, as far as
 * there is room. Null when the ids of so many hits leave no room for that.
 */
internal suspend fun renderMatches(
    page: PassageMatches,
    terms: List<String>,
    found: String,
    note: String?,
    maxChars: Int,
): String? {
    val run = currentRunMark()
    fun encode(hits: List<PassageResult>) =
        Json.encodeToString(PassagesResult.serializer(), PassagesResult(run, found, hits, page.nextCursor, note))

    fun Passage.hit(excerpt: String) = PassageResult(id, documentId, locator, contentHash, excerpt = excerpt)
    val passages = page.passages
    var left = maxChars - encode(passages.map { if (it.citable) it.hit("") else it.result("", nextFrom = it.text.length) }).length
    if (left < passages.size * MIN_TEXT_CHARS) return null
    val folded = terms.map(::foldedTerm)
    val budget = minOf(MAX_EXCERPT_CHARS, left / maxOf(passages.size, 1))
    val excerpts = passages.map { if (it.citable) excerptOf(it.text, folded, budget) else "" }
    left -= excerpts.sumOf { excerpt -> excerpt.sumOf { encodedChars(it) } }
    val notes = passages.count { !it.citable }
    return encode(
        passages.mapIndexed { i, passage ->
            if (passage.citable) return@mapIndexed passage.hit(excerpts[i])
            val end = endWithin(passage.text, 0, left / notes)
            passage.result(passage.text.substring(0, end), nextFrom = end.takeIf { it < passage.text.length })
        },
    )
}

/** The documents, or null when they do not fit in [maxChars]. */
internal fun renderDocuments(page: DocumentPage, note: String?, maxChars: Int): String? {
    val documents = page.documents.map { DocumentResult(it.id, it.name, it.passageCount, it.firstLocator) }
    return Json.encodeToString(DocumentsResult.serializer(), DocumentsResult(documents, page.nextCursor, note))
        .takeIf { it.length <= maxChars }
}

/** The end of the longest piece of [text] from [start] that takes at most [budget] characters in a JSON string. */
internal fun endWithin(text: String, start: Int, budget: Int): Int {
    var used = 0
    var end = start
    while (end < text.length) {
        used += encodedChars(text[end])
        if (used > budget) break
        end++
    }
    return if (end < text.length && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end - 1 else end
}

internal fun encodedChars(char: Char): Int = when {
    char == '"' || char == '\\' || char in "\n\r\t\b\u000C" -> 2
    char < ' ' -> 6
    else -> 1
}
