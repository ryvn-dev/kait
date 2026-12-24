package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.output.Response
import dev.langchain4j.store.embedding.EmbeddingSearchRequest
import dev.langchain4j.store.embedding.EmbeddingSearchResult
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore

/** Counts words into a vector, the same one every time: texts that share words are close. No text has a zero vector. */
internal class WordModel : EmbeddingModel {
    override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> =
        Response.from(segments.map { vectorOf(it.text()) })

    private fun vectorOf(text: String): Embedding {
        val vector = FloatArray(DIMENSION)
        vector[0] = 0.1f
        Regex("\\p{L}+").findAll(text.lowercase()).forEach { word ->
            vector[1 + Math.floorMod(word.value.hashCode(), DIMENSION - 1)] += 1f
        }
        return Embedding.from(vector)
    }

    private companion object {
        const val DIMENSION = 64
    }
}

/** An in-memory store that notes what it was asked and what it holds. */
internal open class RecordingStore : InMemoryEmbeddingStore<TextSegment>() {
    val requests = mutableListOf<EmbeddingSearchRequest>()
    val segments = mutableListOf<TextSegment>()

    override fun search(request: EmbeddingSearchRequest): EmbeddingSearchResult<TextSegment> {
        requests += request
        return super.search(request)
    }

    override fun addAll(ids: List<String>, embeddings: List<Embedding>, embedded: List<TextSegment>) {
        segments += embedded
        super.addAll(ids, embeddings, embedded)
    }
}

/** A store that takes a filter, says nothing and searches without it. */
internal class FilterDroppingStore : InMemoryEmbeddingStore<TextSegment>() {
    override fun search(request: EmbeddingSearchRequest): EmbeddingSearchResult<TextSegment> = super.search(
        EmbeddingSearchRequest.builder()
            .queryEmbedding(request.queryEmbedding())
            .maxResults(request.maxResults())
            .minScore(request.minScore())
            .build(),
    )
}

/** A store whose every search ends with [answer]. */
internal class ScriptedStore(
    private val answer: (EmbeddingSearchRequest) -> EmbeddingSearchResult<TextSegment>,
) : InMemoryEmbeddingStore<TextSegment>() {
    override fun search(request: EmbeddingSearchRequest): EmbeddingSearchResult<TextSegment> = answer(request)
}
