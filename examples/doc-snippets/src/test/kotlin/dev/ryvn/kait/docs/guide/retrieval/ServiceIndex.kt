@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.retrieval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassageCursor
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope

/** Stands for the client of a vector store or a search service. */
interface SearchClient {
    suspend fun query(text: String, mustMatchAll: Map<String, String>, offset: Int, count: Int): List<StoredRecord>

    suspend fun get(id: String): StoredRecord?
}

class StoredRecord(val id: String, val documentId: String, val page: Int, val text: String, val owner: Map<String, String>)

// region own-index
class ServiceIndex(private val client: SearchClient) : PassageSearch {
    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        val offset = if (cursor == null) 0 else PassageCursor.positionOf(cursor, query, scope).toInt()
        // The filter goes to the service. One more than the limit shows whether there is a next page.
        val found = client.query(query, mustMatchAll = scope.pairs, offset, count = limit + 1)
        return PassagePage(
            passages = found.take(limit).map(::toPassage),
            nextCursor = if (found.size > limit) PassageCursor.of("${offset + limit}", query, scope) else null,
        )
    }

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        client.get(id)?.let(::toPassage)?.takeIf { scope.admits(it.scope) }

    // The scope comes from the stored record, not from the request.
    private fun toPassage(record: StoredRecord) =
        Passage(record.id, record.documentId, "page ${record.page}", record.text, SearchScope(record.owner))
}
// endregion
