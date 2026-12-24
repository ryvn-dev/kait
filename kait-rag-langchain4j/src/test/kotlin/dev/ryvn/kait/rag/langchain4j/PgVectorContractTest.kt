@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.store.embedding.pgvector.MetadataStorageMode
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument

/**
 * `PassageSearchContract` over `PgVectorEmbeddingStore` in a table that also holds a large tenant; see
 * [PgVectorDatabase] for the variables that name the database and the index.
 */
abstract class PgVectorContract(private val mode: MetadataStorageMode) : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch {
        PgVectorDatabase.assumeAvailable()
        val table = PgVectorDatabase.tableWithBulk(mode)
        val index = LangChain4jDocumentIndex(PgVectorDatabase.store(table, mode), SpreadModel(), searchesEveryPassage = PgVectorDatabase.exact)
        documents.forEach { index.put(it.documentId, listOf(DocumentPart(it.text, it.locator)), it.scope) }
        return index
    }
}

class PgVectorJsonContractTest : PgVectorContract(MetadataStorageMode.COMBINED_JSON)

class PgVectorJsonbContractTest : PgVectorContract(MetadataStorageMode.COMBINED_JSONB)

class PgVectorColumnsContractTest : PgVectorContract(MetadataStorageMode.COLUMN_PER_KEY)
