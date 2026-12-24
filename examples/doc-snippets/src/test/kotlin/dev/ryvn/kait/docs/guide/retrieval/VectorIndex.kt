@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.retrieval

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.store.embedding.EmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.langchain4j.LangChain4jDocumentIndex

// region vector-index
fun contractIndex(store: EmbeddingStore<TextSegment>, embeddingModel: EmbeddingModel) =
    LangChain4jDocumentIndex(store, embeddingModel)

suspend fun indexPages(index: LangChain4jDocumentIndex, tenant: String, contractId: String, pages: List<String>) {
    index.put(
        documentId = contractId,
        parts = pages.mapIndexed { i, text -> DocumentPart(text, locator = "page ${i + 1}") },
        scope = SearchScope("tenant" to tenant),
    )
}
// endregion
