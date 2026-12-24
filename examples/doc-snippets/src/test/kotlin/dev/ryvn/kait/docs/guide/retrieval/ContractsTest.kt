@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.retrieval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContractsTest {
    private val index = InMemoryDocumentIndex().also {
        indexPages(it, "acme", "lease.pdf", listOf("The rent is 900 euros a month.", "The notice period is three months."))
    }
    private val history = InMemoryCheckpointer()

    private suspend fun answerCiting(locator: String): Answer {
        val passage = index.search("rent", SearchScope("tenant" to "acme"), limit = 1).passages.single()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"rent"}"""),
            FakeStep.reply("""{"text":"900 euros","citations":[{"passageId":"${passage.id}","locator":"$locator"}]}"""),
        )
        return ask(contractAgent(model, index, history), history, "What is the rent?", User("acme"), "chat-1")
    }

    @Test
    fun `an answer that cites a returned page is accepted`() = runTest {
        assertEquals("900 euros", answerCiting("page 1").text)
    }

    @Test
    fun `an answer that cites a page no search returned is refused`() = runTest {
        assertContains(assertFailsWith<IllegalStateException> { answerCiting("page 7") }.message!!, "page 7")
    }

    @Test
    fun `an agent that was given one ability has its tool and not the others`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.reply("The rent is 900 euros."))

        exactLookupAgent(model, index).invoke("What is the rent?", User("acme"))

        assertEquals(listOf("search", "read_passage", "find_text"), model.requests.single().tools.map { it.name })
    }
}
