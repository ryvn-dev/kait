@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import java.text.Normalizer
import kotlin.math.ln

/**
 * Experimental: a keyword index in memory, for tests, examples and small data in one process. It is lost with the
 * process, scores every passage of the scope on every search, and matches words, not meaning: no synonyms and no word
 * forms, so `rent` does not find `rents`.
 *
 * It ranks with BM25 (k1 1.2, b 0.75), with word counts of the caller's scope alone, so that other tenants' documents
 * do not show in the order. Text in Chinese, Japanese, Thai and other scripts without spaces matches by single
 * characters and neighbouring pairs. [chunkChars] and [overlapChars] are those of [chunkPassages]. Safe for concurrent
 * use: a search sees each [put] and [remove] whole or not at all. A document changed between two pages of one search
 * can make a passage appear twice or not at all.
 *
 * It has every [PassageAbility]. [findText] compares letters whatever way Unicode writes them, a ligature with its plain
 * letters too, and counts exactly. Documents come in the order in which they were first [put].
 */
@ExperimentalKaitApi
public class InMemoryDocumentIndex(
    private val chunkChars: Int = DEFAULT_CHUNK_CHARS,
    private val overlapChars: Int = DEFAULT_OVERLAP_CHARS,
) : PassageSearch {
    override val abilities: Set<PassageAbility> = PassageAbility.entries.toSet()

    private val writes = Any()

    @Volatile
    private var state = State(emptyMap(), emptySet())

    init {
        requireChunkSizes(chunkChars, overlapChars)
    }

    /**
     * Stores a document under [scope], split into passages, and returns them. It replaces what this [documentId] had
     * under the same scope: a passage with the same text at the same position keeps its id, and every other old id is
     * gone. Under another scope it is another document; to move one, [remove] it there. A document without text throws
     * [IllegalArgumentException], and a [documentId] that [remove] or [removeAll] retired in this scope throws
     * [IllegalStateException]; nothing changes then.
     */
    public fun put(documentId: String, parts: List<DocumentPart>, scope: SearchScope): List<Passage> {
        val passages = chunkPassages(documentId, parts, scope, chunkChars, overlapChars)
        require(passages.isNotEmpty()) {
            "Document '$documentId' has no text, so it was not indexed. A scanned file needs text recognition first; " +
                "to delete a document call remove."
        }
        val chunks = passages.map(::Chunk)
        val key = DocumentKey(documentId, scope)
        synchronized(writes) {
            check(key !in state.retired) {
                "Document id '$documentId' was removed from this scope, so it was not indexed: an old citation must not " +
                    "point to a new text. Use a new id, for example with a version in it."
            }
            state = State(state.documents + (key to chunks), state.retired)
        }
        return passages
    }

    /** Stores a document of one part without a locator: its passages are located by character range. */
    public fun put(documentId: String, text: String, scope: SearchScope): List<Passage> =
        put(documentId, listOf(DocumentPart(text)), scope)

    /**
     * Deletes the document [documentId] wherever [scope] admits it, and returns whether there was one. Its passage ids
     * stop resolving at once, and the document id is retired for good under the scope it had: [put] refuses it there.
     */
    public fun remove(documentId: String, scope: SearchScope): Boolean =
        retire { it.documentId == documentId && scope.admits(it.scope) } > 0

    /**
     * Deletes every document that [scope] admits, as [remove] does, and returns how many. There is no call that
     * empties the index: a [SearchScope] cannot be empty.
     */
    public fun removeAll(scope: SearchScope): Int = retire { scope.admits(it.scope) }

    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        requireLimit(limit)
        val offset = if (cursor == null) 0 else offsetOf(PassageCursor.positionOf(cursor, query, scope))
        val hits = rank(terms(query).toSet(), state.chunksIn(scope))
        val end = minOf(hits.size.toLong(), offset.toLong() + limit).toInt()
        if (offset >= end) return PassagePage(emptyList())
        return PassagePage(
            hits.subList(offset, end).map { it.passage },
            nextCursor = if (end < hits.size) PassageCursor.of(end.toString(), query, scope) else null,
        )
    }

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        state.chunksIn(scope).firstOrNull { it.passage.id == id }?.passage

    override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?): List<Passage> {
        requireLimit(limit)
        return state.chunksIn(scope)
            .map { it.passage }
            .filter { it.locator == locator && (documentIds == null || it.documentId in documentIds) }
            .take(limit)
    }

    override suspend fun findText(
        terms: List<String>,
        scope: SearchScope,
        limit: Int,
        cursor: String?,
        documentIds: Set<String>?,
    ): PassageMatches {
        requireLimit(limit)
        val wanted = terms.map(::foldedTerm)
        require(wanted.size in 1..MAX_TERMS && wanted.none { it.isEmpty() }) {
            "findText got ${terms.size} terms, ${wanted.count { it.isEmpty() }} of them blank; pass 1 to $MAX_TERMS words or phrases."
        }
        val offset = if (cursor == null) 0 else offsetOf(PassageCursor.positionOf(cursor, terms, scope, documentIds))
        val matches = state.chunksIn(scope).filter { chunk ->
            (documentIds == null || chunk.passage.documentId in documentIds) && wanted.any { it in chunk.folded }
        }
        val (page, next) = matches.pageAt(offset, limit)
        return PassageMatches(page.map { it.passage }, matches.size, next?.let { PassageCursor.of(it, terms, scope, documentIds) })
    }

    override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?): DocumentPage {
        requireLimit(limit)
        val offset = if (cursor == null) 0 else offsetOf(PassageCursor.positionOf(cursor, scope))
        val (page, next) = state.documentsIn(scope).entries.toList().pageAt(offset, limit)
        return DocumentPage(
            page.map { (key, chunks) ->
                IndexedDocument(key.documentId, chunks.size, key.scope).withFirstLocator(chunks.first().passage.locator)
            },
            next?.let { PassageCursor.of(it, scope) },
        )
    }

    /** The items from [offset] on, and the position of the page after them. */
    private fun <T> List<T>.pageAt(offset: Int, limit: Int): Pair<List<T>, String?> {
        if (offset > 0 && offset >= size) {
            throw CursorRefusedException(
                "The documents changed since the page before, which left nothing for this cursor. Search again without a cursor.",
            )
        }
        val end = minOf(size.toLong(), offset.toLong() + limit).toInt()
        return subList(offset, end) to if (end < size) "$end" else null
    }

    private fun requireLimit(limit: Int) = require(limit > 0) { "limit is $limit; ask for 1 passage or more." }

    private fun offsetOf(position: String): Int = position.toIntOrNull()?.takeIf { it > 0 }
        ?: throw CursorRefusedException(
            "The cursor has no position of this index, so nothing was searched. Search again without a cursor.",
        )

    private fun retire(matches: (DocumentKey) -> Boolean): Int = synchronized(writes) {
        val gone = state.documents.keys.filter(matches).toSet()
        state = State(state.documents - gone, state.retired + gone)
        gone.size
    }

    private fun rank(query: Set<String>, chunks: List<Chunk>): List<Chunk> {
        val averageLength = chunks.sumOf { it.length }.toDouble() / maxOf(chunks.size, 1)
        val rarity = query.associateWith { term ->
            val holding = chunks.count { term in it.counts }
            ln(1 + (chunks.size - holding + 0.5) / (holding + 0.5))
        }
        return chunks
            .map { chunk ->
                chunk to rarity.entries.sumOf { (term, weight) ->
                    val count = chunk.counts[term] ?: 0
                    weight * count * (K1 + 1) / (count + K1 * (1 - B + B * chunk.length / averageLength))
                }
            }
            .filter { (_, score) -> score > 0 }
            .sortedWith(compareByDescending<Pair<Chunk, Double>> { it.second }.thenBy { it.first.passage.id })
            .map { it.first }
    }

    private data class DocumentKey(val documentId: String, val scope: SearchScope)

    private class Chunk(val passage: Passage) {
        val counts: Map<String, Int> = terms(passage.text).groupingBy { it }.eachCount()
        val length: Int = counts.values.sum()
        val folded: String = FoldedText(passage.text).text
    }

    private class State(val documents: Map<DocumentKey, List<Chunk>>, val retired: Set<DocumentKey>) {
        fun documentsIn(scope: SearchScope): Map<DocumentKey, List<Chunk>> = documents.filterKeys { scope.admits(it.scope) }

        fun chunksIn(scope: SearchScope): List<Chunk> = documentsIn(scope).values.flatten()
    }

    private companion object {
        const val K1 = 1.2
        const val B = 0.75
    }
}

private val scriptsWithoutSpaces = setOf(
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.THAI,
    Character.UnicodeScript.LAO,
    Character.UnicodeScript.KHMER,
    Character.UnicodeScript.MYANMAR,
)

/** Lower-case runs of letters and digits; in a script without spaces, each character and each neighbouring pair. */
internal fun terms(text: String): List<String> {
    val terms = mutableListOf<String>()
    val word = StringBuilder()
    var previous: String? = null
    fun endWord() {
        if (word.isNotEmpty()) terms += word.toString()
        word.clear()
    }
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().codePoints().forEach { point ->
        val char = String(Character.toChars(point))
        when {
            !isWordCharacter(point) -> {
                endWord()
                previous = null
            }
            Character.UnicodeScript.of(point) in scriptsWithoutSpaces -> {
                endWord()
                terms += char
                previous?.let { terms += it + char }
                previous = char
            }
            else -> {
                previous = null
                word.append(char)
            }
        }
    }
    endWord()
    return terms
}

private fun isWordCharacter(point: Int): Boolean =
    Character.isLetterOrDigit(point) ||
        Character.getType(point) == Character.NON_SPACING_MARK.toInt() ||
        Character.getType(point) == Character.COMBINING_SPACING_MARK.toInt()
