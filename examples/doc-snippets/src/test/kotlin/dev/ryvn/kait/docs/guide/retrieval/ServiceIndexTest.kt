@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.retrieval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument

/** A service that holds its records in a list; `notice` and the like match by plain containment. */
private class ListClient(private val records: List<StoredRecord>) : SearchClient {
    override suspend fun query(text: String, mustMatchAll: Map<String, String>, offset: Int, count: Int): List<StoredRecord> =
        records.filter { it.owner.entries.containsAll(mustMatchAll.entries) && text in it.text }.drop(offset).take(count)

    override suspend fun get(id: String): StoredRecord? = records.find { it.id == id }
}

private fun clientWith(documents: List<StoredDocument>): SearchClient =
    ListClient(documents.map { StoredRecord("${it.documentId}#0", it.documentId, page = 1, it.text, it.scope.pairs) })

// region contract
class ServiceIndexTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch = ServiceIndex(clientWith(documents))
}
// endregion
