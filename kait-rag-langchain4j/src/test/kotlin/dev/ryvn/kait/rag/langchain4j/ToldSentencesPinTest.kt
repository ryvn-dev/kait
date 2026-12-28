@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class ToldPinUser(val tenant: String)

@OptIn(ExperimentalKaitApi::class)
class ToldSentencesPinTest {
    @Test
    fun `a page after the match window tells the model to search narrower`(): Unit = runBlocking {
        val scope = SearchScope("tenant" to "acme")
        val index = LangChain4jDocumentIndex(
            InMemoryEmbeddingStore<TextSegment>(),
            WordModel(),
            maxMatches = 2,
            searchesEveryPassage = true,
        )
        index.put(
            "lease.pdf",
            listOf(
                DocumentPart("The rent one.", "page 1"),
                DocumentPart("The rent two.", "page 2"),
                DocumentPart("The rent three.", "page 3"),
            ),
            scope,
        )
        val cursor = assertNotNull(index.search("the rent", scope, limit = 5).nextCursor)
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"the rent","cursor":"$cursor"}"""),
            FakeStep.reply("There may be more."),
        )
        val agent = createAgent<ToldPinUser> {
            this.model = model
            tools { searchTools(index, about = "the user's contracts") { user -> SearchScope("tenant" to user.tenant) } }
        }

        val output = agent.invoke("List every rent.", ToldPinUser("acme")).messages
            .filterIsInstance<Message.ToolOutput>().single()

        assertTrue(output.isError)
        assertEquals(
            "Error: KAIT-E104: The pages before gave the 2 best matches of this query, so no further page was " +
                "read, although more passages may match. Search again with a narrower query.",
            output.text,
        )
    }
}
