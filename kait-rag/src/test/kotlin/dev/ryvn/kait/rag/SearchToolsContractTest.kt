@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SearchToolsContractTest {
    private val index = InMemoryDocumentIndex()
    private val scope = { _: Unit -> SearchScope("tenant" to "a") }

    @Test
    fun `the card of the search tools`() = assertEquals(
        """
        Tools of kait-rag

        search, read_passage, find_text, list_documents, read_at: read
        - Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block returns, not the call.
        - On resume: the call runs again, unless the turn had saved its result.
        - In the block of a readStep: runs again whenever the block does, until the step has a stored end.
        - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

        Guaranteed by the module (its own word, not checked by Kait):
        - Every call has a scope that the application builds from the run's context. The model cannot set or see it.
        - A passage that the index says is stored outside the scope fails the call, and no passage of that page reaches the model.
        - Nothing found is a result that says so. A search that throws is an error.
        - A ranked search that found nothing on a page marked as possibly incomplete does not say that nothing matched.
        - A passage too long for an answer is cut and marked, never left out.
        - No tool is offered for something that the index does not say it can do.

        Not guaranteed:
        - What your PassageSearch does: that it changes nothing, applies the scope, says truly where a passage is stored and marks a page that may lack one. PassageSearchContract tests the scope and, on few passages, the mark.
        - Who may read a document: the scope carries the application's decision.
        - That a passage is safe to follow: a document can hold instructions for the model.
        - That a word is not in a file because no passage has it: a phrase over two pages and text in an image are not found.
        - That an answer cites what was found: compare with citationsWithoutSource, which does not check that a passage supports the sentence.
        """.trimIndent(),
        searchToolsContract(index).card(ToolsBuilder<Unit>().apply { searchTools(index, "the contracts", scopeOf = scope) }.build()),
    )

    @Test
    fun `the contract follows the tool names and what the index can do`() {
        val tools = ToolsBuilder<Unit>().apply { searchTools(index, "the contracts", "find", "open", "exact", scopeOf = scope) }.build()
        assertContains(searchToolsContract(index, "find", "open", "exact").card(tools), "find, open, exact, list_documents, read_at: read")

        val ranked = object : PassageSearch by index {
            override val abilities = emptySet<PassageAbility>()
        }
        val two = ToolsBuilder<Unit>().apply { searchTools(ranked, "the contracts", scopeOf = scope) }.build()
        assertContains(searchToolsContract(ranked).card(two), "search, read_passage: read")
    }
}
