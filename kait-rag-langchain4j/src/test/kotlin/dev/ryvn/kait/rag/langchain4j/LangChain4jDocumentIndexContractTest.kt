@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument

class LangChain4jDocumentIndexContractTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch {
        val index = LangChain4jDocumentIndex(InMemoryEmbeddingStore(), WordModel(), searchesEveryPassage = true)
        documents.forEach { index.put(it.documentId, listOf(DocumentPart(it.text, it.locator)), it.scope) }
        return index
    }
}
