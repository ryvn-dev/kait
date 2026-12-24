@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.document.Metadata
import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.exception.UnsupportedFeatureException
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.store.embedding.EmbeddingMatch
import dev.langchain4j.store.embedding.EmbeddingSearchRequest
import dev.langchain4j.store.embedding.EmbeddingStore
import dev.langchain4j.store.embedding.filter.Filter
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.rag.CursorRefusedException
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassageAbility
import dev.ryvn.kait.rag.PassageCursor
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.chunkPassages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.sqrt

/**
 * Experimental: a document index in a LangChain4j embedding store, for `searchTools`. [put] splits a document, embeds
 * its passages and stores them with their scope as metadata. Every read sends the caller's scope to the store as a
 * metadata filter, joined with AND, and tests each hit against that filter again.
 *
 * A read fails with [KaitConfigurationException] and returns no passage when the store refuses a metadata filter or
 * returns a segment outside it (KAIT-E260), and when [put] did not store what the store holds (KAIT-E261): in a tool
 * call this ends the run. Other failures of the store and the model are thrown as they are.
 *
 * A vector search has no words to miss: in a scope that holds anything it finds something, however far. Set [minScore],
 * 0 to 1, to a value you measured with your model to leave far matches out. The pages of one query together give its
 * [maxMatches] best matches; a page after them throws a [ToolException] that tells the model so. [chunkChars] and
 * [overlapChars] are those of [chunkPassages].
 *
 * A store with an approximate vector index can leave out passages of a small scope and says nothing. This class cannot see
 * which kind of store it has, so it marks every page with [PassagePage.mayBeIncomplete], and a model that finds nothing
 * reads that a passage may have been missed. Set [searchesEveryPassage] to true only for a store that compares the query
 * with every passage of the scope, such as LangChain4j's in-memory one or a pgvector table without a vector index. A read
 * by id or by place has no such mark: over an approximate index it can miss a passage that exists.
 *
 * Its one ability is [PassageAbility.FetchAt]. A LangChain4j store ranks by a vector: it does not look into the text, count
 * or list, so there is no [findText] and no [listDocuments].
 *
 * The calls block a thread of [Dispatchers.IO]. Cancelling a read interrupts that thread and waits for it, so a client
 * that ignores interrupts runs to its end first. Safe for concurrent use when [store] and [embeddingModel] are.
 */
@ExperimentalKaitApi
public class LangChain4jDocumentIndex(
    private val store: EmbeddingStore<TextSegment>,
    private val embeddingModel: EmbeddingModel,
    private val minScore: Double = 0.0,
    private val maxMatches: Int = 50,
    private val chunkChars: Int = 1_000,
    private val overlapChars: Int = 150,
    private val searchesEveryPassage: Boolean = false,
) : PassageSearch {
    @Volatile
    private var constantVector: Embedding? = null

    /** True once this store is known to hold a passage of [put]: an empty answer then means that nothing was found. */
    @Volatile
    private var holdsPassages = false

    override val abilities: Set<PassageAbility> = setOf(PassageAbility.FetchAt)

    init {
        require(minScore in 0.0..1.0) { "minScore is $minScore; use 0 to 1, where 0 leaves nothing out." }
        require(maxMatches in 1..<Int.MAX_VALUE) { "maxMatches is $maxMatches; use 1 or more, for example 50." }
    }

    /**
     * Stores a document under [scope], split into passages, and returns them. It replaces what this [documentId] had
     * under the same scope: a passage with the same text at the same position keeps its id, and every other old id is
     * gone. Under another scope it is another document.
     *
     * The store has no transaction. The old passages stay until the new ones are embedded; then they are removed and the
     * new ones added, which a cancellation does not stop. A search in between can miss the document, and when the store
     * fails there it stays missing: call [put] again. Do not put one document from two places at once.
     *
     * A document without text and a scope key with other characters than letters, digits and underscores throw
     * [IllegalArgumentException], and a store that cannot remove by a metadata filter throws KAIT-E260; nothing changes
     * then.
     */
    public suspend fun put(documentId: String, parts: List<DocumentPart>, scope: SearchScope): List<Passage> {
        requireFilterable(scope)
        val passages = chunkPassages(documentId, parts, scope, chunkChars, overlapChars)
        require(passages.isNotEmpty()) {
            "Document '$documentId' has no text, so nothing was stored or replaced. A scanned file needs text " +
                "recognition first; to delete a document call remove."
        }
        val segments = passages.map(::segmentOf)
        val embeddings = blocking { embeddingModel.embedAll(segments).content() }
        check(embeddings.size == segments.size) {
            "The embedding model returned ${embeddings.size} embeddings for ${segments.size} passages, so document " +
                "'$documentId' was not stored or replaced. Check the model."
        }
        write(documentId) {
            store.removeAll(metadataKey(DOCUMENT).isEqualTo(documentId).and(metadataKey(SCOPE).isEqualTo(scope.asText())))
            store.addAll(passages.map(::rowOf), embeddings, segments)
        }
        holdsPassages = true
        return passages
    }

    /**
     * Deletes the document [documentId] wherever [scope] admits it. Nothing happens when there is none. The document id
     * can be used again.
     */
    public suspend fun remove(documentId: String, scope: SearchScope) {
        val filter = filterOf(scope).and(metadataKey(DOCUMENT).isEqualTo(documentId))
        write(documentId) { store.removeAll(filter) }
    }

    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        requireLimit(limit)
        val filter = filterOf(scope)
        val offset = if (cursor == null) 0 else offsetOf(PassageCursor.positionOf(cursor, query, scope))
        val vector = blocking { embeddingModel.embed(query).content() }
        // Every page asks for the same matches and cuts its part out: a store may order ties, and an approximate one pick
        // its candidates, by how many it is asked for. The one match more tells whether the window is all there is.
        val hits = find(filter, vector, query, maxMatches + 1, minScore)
        val window = hits.take(maxMatches).distinctBy { it.id }
        val more = hits.size > maxMatches
        if (offset >= window.size) {
            if (more) throw endOfWindow()
            return page(emptyList(), nextCursor = null)
        }
        val end = minOf(offset.toLong() + limit, window.size.toLong()).toInt()
        return page(
            window.subList(offset, end),
            nextCursor = if (more || end < window.size) PassageCursor.of("$end", query, scope) else null,
        )
    }

    private fun page(passages: List<Passage>, nextCursor: String?) =
        PassagePage(passages, nextCursor).withMayBeIncomplete(!searchesEveryPassage)

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        find(filterOf(scope).and(metadataKey(ID).isEqualTo(id)), constantVector(), id, 1).firstOrNull()

    override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?): List<Passage> {
        requireLimit(limit)
        val there = filterOf(scope).and(metadataKey(LOCATOR).isEqualTo(locator))
        if (documentIds != null && documentIds.isEmpty()) return emptyList()
        val filter = if (documentIds == null) there else there.and(metadataKey(DOCUMENT).isIn(documentIds))
        return find(filter, constantVector(), locator, limit).sortedWith(compareBy({ it.documentId }, { it.scope.asText() }, { positionOf(it.id) }))
    }

    /** The passages that [filter] admits, best first. One hit outside it fails the call: the rest was cut short by it. */
    private suspend fun find(
        filter: Filter,
        vector: Embedding,
        query: String,
        count: Int,
        minScore: Double = 0.0,
    ): List<Passage> {
        val found = matches(filter, vector, query, count, minScore).map { passageOf(it, filter) }
        if (found.isEmpty()) requireOwnPassages(vector, query) else holdsPassages = true
        return found
    }

    private suspend fun matches(
        filter: Filter?,
        vector: Embedding,
        query: String,
        count: Int,
        minScore: Double = 0.0,
    ): List<EmbeddingMatch<TextSegment>> {
        val request = EmbeddingSearchRequest.builder()
            .query(query)
            .queryEmbedding(vector)
            .maxResults(count)
            .minScore(minScore)
            .filter(filter)
            .build()
        return blocking {
            supported("take a metadata filter, so nothing was searched") { store.search(request).matches() }
        }
    }

    /**
     * Nothing in the scope is an answer only from a store that [put] filled. Reads whether there is a passage of ours, then
     * whether there is anything at all, in any scope, and returns none of it.
     */
    private suspend fun requireOwnPassages(vector: Embedding, query: String) {
        if (holdsPassages) return
        if (matches(metadataKey(FORMAT).isEqualTo(FORMAT_1), vector, query, 1).isNotEmpty()) {
            holdsPassages = true
        } else if (matches(null, vector, query, 1).isNotEmpty()) {
            throw KaitConfigurationException(
                "KAIT-E261",
                "The embedding store ${store.javaClass.name} holds segments, but none that LangChain4jDocumentIndex.put " +
                    "stored, so a search by scope cannot find them. Store the documents with put, or implement " +
                    "PassageSearch yourself for segments with other metadata.",
            )
        }
    }

    private fun passageOf(match: EmbeddingMatch<TextSegment>, filter: Filter): Passage {
        val segment: TextSegment = match.embedded() ?: throw unreadable(match, "it has no text")
        val metadata = segment.metadata().toMap()
        metadata.forEach { (key, value) ->
            if (key.startsWith(PREFIX) && value !is String) {
                throw unreadable(match, "its metadata '$key' is a ${value.javaClass.simpleName} and not a String")
            }
        }
        if (!filter.test(segment.metadata())) {
            throw KaitConfigurationException(
                "KAIT-E260",
                "The embedding store ${store.javaClass.name} returned segment ${match.embeddingId()} outside the metadata " +
                    "filter of the call, so no passage was returned. Use a store, or a configuration of it, that applies " +
                    "the filter and compares values whole and case-sensitively.",
            )
        }
        fun text(key: String) = metadata[key] as String? ?: throw unreadable(match, "its metadata '$key' is missing")
        val pairs = metadata.keys.filter { it.startsWith(SCOPE_PREFIX) }.associate { it.removePrefix(SCOPE_PREFIX) to text(it) }
        return try {
            Passage(text(ID), text(DOCUMENT), text(LOCATOR), segment.text(), SearchScope(pairs))
        } catch (e: IllegalArgumentException) {
            throw unreadable(match, "its metadata is not that of a passage", e)
        }
    }

    private fun unreadable(match: EmbeddingMatch<TextSegment>, why: String, cause: Throwable? = null) = KaitConfigurationException(
        "KAIT-E261",
        "Segment ${match.embeddingId()} of the embedding store ${store.javaClass.name} is not one that " +
            "LangChain4jDocumentIndex.put stored: $why. No passage was returned. Put its document again, and let nothing " +
            "else write metadata that starts with '$PREFIX'.",
        cause,
    )

    /** For the model, which can only ask something else; a [KaitConfigurationException] would end its run. */
    private fun endOfWindow() = ToolException(
        "search",
        "The pages before gave the $maxMatches best matches of this query, so no further page was read, although more " +
            "passages may match. Search again with a narrower query.",
    )

    /** A read by id or by place has no text to embed, and a search needs a vector: this one only has the right length. */
    private suspend fun constantVector(): Embedding = constantVector ?: run {
        val dimension = blocking { embeddingModel.dimension() }
        Embedding.from(FloatArray(dimension) { 1 / sqrt(dimension.toFloat()) }).also { constantVector = it }
    }

    /** Interrupted when the caller is cancelled. A client may turn the interrupt into a failure of its own; it is no failure. */
    private suspend fun <T> blocking(call: () -> T): T = try {
        runInterruptible(Dispatchers.IO) { call() }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw e
    }

    private suspend fun write(documentId: String, call: () -> Unit) = withContext(NonCancellable + Dispatchers.IO) {
        supported("remove by a metadata filter or add under given ids, so the write of document '$documentId' stopped", call)
    }

    private fun <T> supported(what: String, call: () -> T): T = try {
        call()
    } catch (e: UnsupportedFeatureException) {
        throw unsupported(what, e)
    } catch (e: UnsupportedOperationException) {
        throw unsupported(what, e)
    }

    private fun unsupported(what: String, cause: Exception) = KaitConfigurationException(
        "KAIT-E260",
        "The embedding store ${store.javaClass.name} does not $what. Use a store, or a configuration of it, that does.",
        cause,
    )

    private companion object {
        const val PREFIX = "kait_"

        /** The layout of the metadata below, on every passage. */
        const val FORMAT = "kait_format"
        const val FORMAT_1 = "1"
        const val ID = "kait_id"
        const val DOCUMENT = "kait_document"
        const val LOCATOR = "kait_locator"

        /** The whole scope as one text, so that [put] replaces what is under this scope and not what a narrower one has. */
        const val SCOPE = "kait_scope"

        /** One key for each pair of the scope, which a search filters by. */
        const val SCOPE_PREFIX = "kait_scope_"

        /** A dot is a path in some stores, and others take a metadata key only when it is a plain name. */
        val FILTERABLE_KEY = Regex("[A-Za-z0-9_]+")

        fun requireLimit(limit: Int) = require(limit > 0) { "limit is $limit; ask for 1 passage or more." }

        fun requireFilterable(scope: SearchScope) {
            val key = scope.pairs.keys.firstOrNull { !FILTERABLE_KEY.matches(it) } ?: return
            throw IllegalArgumentException(
                "The search scope has the key '$key', which not every embedding store can filter by, so nothing was stored " +
                    "or searched. Use letters, digits and underscores only, for example 'tenant_id'.",
            )
        }

        fun filterOf(scope: SearchScope): Filter {
            requireFilterable(scope)
            return scope.pairs
                .map { (key, value) -> metadataKey(SCOPE_PREFIX + key).isEqualTo(value) }
                .reduce { all, pair -> all.and(pair) }
        }

        /** With each value's length, so that no two scopes have one text. */
        fun SearchScope.asText(): String =
            pairs.toSortedMap().entries.joinToString(";") { (key, value) -> "$key=${value.length}:$value" }

        fun segmentOf(passage: Passage): TextSegment = TextSegment.from(
            passage.text,
            Metadata.from(
                mapOf(
                    FORMAT to FORMAT_1,
                    ID to passage.id,
                    DOCUMENT to passage.documentId,
                    LOCATOR to passage.locator,
                    SCOPE to passage.scope.asText(),
                ) + passage.scope.pairs.mapKeys { (key, _) -> SCOPE_PREFIX + key },
            ),
        )

        /** Some stores take only a UUID, and one that replaces by id must never replace a row of another scope. */
        fun rowOf(passage: Passage): String =
            UUID.nameUUIDFromBytes("${passage.scope.asText()} ${passage.id}".toByteArray()).toString()

        /** Where [chunkPassages] put the passage in its document: its ids are the document id, `#`, that number, `-` and a hash. */
        fun positionOf(id: String): Int = id.substringAfterLast('#').substringBefore('-').toIntOrNull() ?: Int.MAX_VALUE

        fun offsetOf(position: String): Int = position.toIntOrNull()?.takeIf { it > 0 }
            ?: throw CursorRefusedException(
                "The cursor has no position of this index, so nothing was searched. Search again without a cursor.",
            )
    }
}
