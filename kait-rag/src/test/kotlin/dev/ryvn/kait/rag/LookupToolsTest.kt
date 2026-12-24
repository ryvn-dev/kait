@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LookupToolsTest {
    private val index = InMemoryDocumentIndex()
    private val acme = SearchScope("tenant" to "acme")
    private val globex = SearchScope("tenant" to "globex")

    private fun put(id: String, vararg pages: String, scope: SearchScope = acme) =
        index.put(id, pages.mapIndexed { i, text -> DocumentPart(text, "page ${i + 1}") }, scope)

    /** Makes each call in turn, whatever the result before it. */
    private suspend fun calls(
        vararg calls: Pair<String, String>,
        search: PassageSearch = index,
        maxChars: Int = 8_000,
        errors: MutableList<Throwable> = mutableListOf(),
    ): AgentResult {
        val steps = calls.map { (tool, input) -> FakeStep.toolCall(tool, input) } + FakeStep.reply("done")
        return agentOver(search, FakeModel.ofSteps(*steps.toTypedArray()), limit = 1, maxChars = maxChars, errors = errors)
            .invoke("Look it up", User("acme"))
    }

    @Test
    fun `an exact search begins with the count and gives an excerpt of each match in document order`() = runTest {
        val filler = "The parties agree on this point as well. ".repeat(10)
        val lease = put("lease", "A penalty is due.", "The rent is 900.", "$filler Then a late payment costs a PENALTY of 5%. $filler")
        put("annex", "No penalty applies here.")
        put("theirs", "A penalty of 50%.", scope = globex)

        val result = calls("find_text" to """{"terms":["penalty"]}""")

        val output = result.outputs().single()
        assertContains(output.text, Regex("^\\{\"run\":\"[0-9a-f]+\",\"found\":\"3 passages match, at 3 places\",\"passages\":"))
        val hits = output.json().passages()
        assertEquals(listOf("lease" to "page 1", "lease" to "page 3", "annex" to "page 1"), hits.map { it.string("document") to it.string("locator") })
        assertTrue(hits.all { it.string("text") == null })
        assertEquals("A penalty is due.", hits[0].string("excerpt"))
        val excerpt = hits[1].string("excerpt")!!
        assertContains(excerpt, "costs a PENALTY of 5%.")
        assertTrue(excerpt.length <= 240 && excerpt.startsWith("…") && excerpt.endsWith("…"), excerpt)
        assertNull(output.json().string("next"))
        val sources = result.sources()
        assertEquals(3, sources.size)
        assertEquals(emptyList(), citationsWithoutSource(listOf(Citation(lease.first().id, "page 1")), sources))
    }

    @Test
    fun `a cut result names the next call and its cursor is for the same terms only`() = runTest {
        repeat(25) { put("note-$it", "The deposit is $it.") }
        val first = calls("find_text" to """{"terms":["deposit"]}""").outputs().single().json()
        val cursor = first.string("next")

        val (second, otherTerms, otherDocument) = calls(
            "find_text" to """{"terms":["deposit"],"cursor":"$cursor"}""",
            "find_text" to """{"terms":["rent"],"cursor":"$cursor"}""",
            "find_text" to """{"terms":["deposit"],"document":"note-1","cursor":"$cursor"}""",
        ).outputs()

        assertEquals("25 passages match", first.string("found"))
        assertEquals(20, first.passages().size)
        assertContains(first.string("note")!!, "call find_text with the same terms")
        assertEquals("25 passages match", second.json().string("found"))
        assertEquals(List(25) { "note-$it" }, (first.passages() + second.json().passages()).map { it.string("document") })
        assertNull(second.json().string("next"))
        for (refused in listOf(otherTerms, otherDocument)) {
            assertTrue(refused.isError)
            assertContains(refused.text, "search again without a cursor")
        }
    }

    @Test
    fun `nothing matched is a result that names the next step`() = runTest {
        put("lease", "The rent is 900.")

        val (nowhere, noSuchDocument, inOne) = calls(
            "find_text" to """{"terms":["penalty"]}""",
            "find_text" to """{"terms":["rent"],"document":"lease.pdf"}""",
            "find_text" to """{"terms":["rent"],"document":"lease"}""",
        ).outputs()

        assertFalse(nowhere.isError)
        assertEquals("0 passages match", nowhere.json().string("found"))
        assertContains(nowhere.json().string("note")!!, "or search for the topic")
        assertContains(noSuchDocument.json().string("note")!!, "Check the document id with list_documents")
        assertEquals("1 passage matches, at 1 place", inOne.json().string("found"))
    }

    @Test
    fun `terms that cannot be looked for are told to the model`() = runTest {
        put("lease", "The rent is 900.")
        val eleven = (1..11).joinToString(",") { "\"t$it\"" }

        val outputs = calls(
            "find_text" to """{"terms":[]}""",
            "find_text" to """{"terms":["rent"," "]}""",
            "find_text" to """{"terms":[$eleven]}""",
        ).outputs()

        assertTrue(outputs.all { it.isError && "Pass 1 to 10 words or phrases" in it.text }, outputs.joinToString { it.text })
        assertContains(outputs[2].text, "There are 11 terms")
    }

    @Test
    fun `a place is read whole, and what does not fit is named by its id`() = runTest {
        val sentences = (1..60).joinToString(" ") { "Sentence $it says one more thing." }
        val pages = put("lease", "The rent is 900.", sentences)
        val pageTwo = pages.filter { it.locator == "page 2" }

        val result = calls("read_at" to """{"document":"lease","locator":"page 2"}""", maxChars = 2_500)
        val whole = calls("read_at" to """{"document":"lease","locator":"page 2"}""").outputs().single().json()

        val shown = result.outputs().single().json()
        assertTrue(result.outputs().single().text.length <= 2_500)
        assertEquals(pageTwo.take(2).map { it.text }, shown.passages().map { it.string("text") })
        assertContains(shown.string("note")!!, "with read_passage, by these ids: ${pageTwo[2].id}.")
        assertEquals(pageTwo.map { it.text }, whole.passages().map { it.string("text") })
        assertNull(whole.string("note"))
        assertEquals(pageTwo.take(2).map { it.id }, result.sources().map { it.passageId })
    }

    @Test
    fun `a passage longer than a result is cut where read_passage goes on`() = runTest {
        val long = Passage("long#0", "long", "page 1", "word ".repeat(500).trim(), acme)
        val search = Fixed(at = listOf(long, long.withId("long#1")))

        val shown = calls("read_at" to """{"document":"long","locator":"page 1"}""", search = search, maxChars = 1_000).outputs().single().json()

        val passage = shown.passages().single()
        assertEquals(passage.string("text")!!.length.toString(), passage.string("nextFrom"))
        assertContains(shown.string("note")!!, "read on with read_passage")
        assertContains(shown.string("note")!!, "long#1")
    }

    @Test
    fun `a place with nothing is a result that says how to name a place`() = runTest {
        put("lease", "The rent is 900.")
        put("theirs", "A penalty of 50%.", scope = globex)

        val outputs = calls(
            "read_at" to """{"document":"lease","locator":"page 7"}""",
            "read_at" to """{"document":"theirs","locator":"page 1"}""",
        ).outputs()

        assertEquals(outputs[0].json(), outputs[1].json(), "another tenant's document reads like none")
        assertFalse(outputs[0].isError)
        assertContains(outputs[0].json().string("note")!!, "list_documents shows the ids and how a locator looks")
    }

    @Test
    fun `the list shows each document with its passages and pages on`() = runTest {
        put("lease", "The rent is 900.", "The notice period is three months.")
        put("theirs", "A penalty of 50%.", scope = globex)
        repeat(7) { put("note-$it", "A note.") }

        val first = calls("list_documents" to "{}", maxChars = 800).outputs().single().json()
        val second = calls("list_documents" to """{"cursor":"${first.string("next")}"}""", maxChars = 800).outputs().single().json()
        val refused = calls("list_documents" to """{"cursor":"1"}""").outputs().single()

        val documents = (first.getValue("documents").jsonArray + second.getValue("documents").jsonArray).map { it.jsonObject }
        assertEquals(listOf("lease") + List(7) { "note-$it" }, documents.map { it.string("id") })
        assertEquals(listOf("2", "page 1"), listOf(documents[0].string("passages"), documents[0].string("first")))
        assertContains(first.string("note")!!, "call list_documents with this next as cursor")
        assertNull(second.string("next"))
        assertTrue(refused.isError)
        val nobody = agentOver(index, FakeModel.ofSteps(FakeStep.toolCall("list_documents", "{}"), FakeStep.reply("done")))
            .invoke("What is there?", User("initech"))
        assertContains(nobody.outputs().single().text, "There are no documents")
        assertEquals(emptyList(), nobody.sources())
    }

    @Test
    fun `whatever is stored outside the scope fails the call`() = runTest {
        val ours = Passage("a#0", "a", "page 1", "our rent", acme)
        val theirs = Passage("a#1", "a", "page 1", "their rent", globex)
        val search = Fixed(
            found = PassageMatches(listOf(ours, theirs), 2),
            at = listOf(ours, theirs),
            documents = listOf(IndexedDocument("a", 1, acme), IndexedDocument("their rent", 1, globex)),
        )
        val errors = mutableListOf<Throwable>()

        val result = calls(
            "find_text" to """{"terms":["rent"]}""",
            "read_at" to """{"document":"a","locator":"page 1"}""",
            "list_documents" to "{}",
            search = search,
            errors = errors,
        )

        assertTrue(result.outputs().all { it.isError && "rent" !in it.text }, result.outputs().joinToString { it.text })
        assertEquals(3, errors.size)
        errors.forEach { assertContains(it.message!!, "outside the scope") }
    }

    @Test
    fun `a read by place that gives another place fails the call`() = runTest {
        val errors = mutableListOf<Throwable>()
        val search = Fixed(at = listOf(Passage("a#0", "a", "page 12", "rent", acme)))

        val output = calls("read_at" to """{"document":"a","locator":"page 1"}""", search = search, errors = errors).outputs().single()

        assertTrue(output.isError)
        assertContains(errors.single().message!!, "at 'page 12'")
    }

    @Test
    fun `a count that stopped and a note of the index are shown as what they are`() = runTest {
        val rent = Passage("a#0", "a", "page 1", "The rent is 900.", acme)
        val note = Passage("note", "note", "about the documents", "Page 2 could not be read.", acme).withCitable(false)
        val search = Fixed(found = PassageMatches(listOf(rent, note), 1_000).withTotalIsAtLeast(true))

        val result = calls("find_text" to """{"terms":["rent"]}""", search = search)
        val exact = calls("find_text" to """{"terms":["rent"]}""", search = Fixed(found = PassageMatches(listOf(rent, note), 1)))

        val shown = result.outputs().single().json()
        assertEquals("at least 1000 passages match", shown.string("found"))
        assertEquals(listOf(null, note.text), shown.passages().map { it.string("text") })
        assertEquals(listOf(null, "false"), shown.passages().map { it.string("citable") })
        assertEquals("1 passage matches, at 1 place", exact.outputs().single().json().string("found"))
        assertEquals(listOf("a#0"), result.sources().map { it.passageId })
    }

    @Test
    fun `long ids make a page smaller, never a result larger or a match lost`() = runTest {
        val ids = List(9) { "document-$it-".padEnd(200, 'x') }
        ids.forEach { put(it, "The deposit is due.") }
        val found = mutableListOf<String?>()
        var cursor: String? = null
        do {
            val input = """{"terms":["deposit"]${cursor?.let { ""","cursor":"$it"""" }.orEmpty()}}"""
            val output = calls("find_text" to input, maxChars = 2_400).outputs().single()
            assertTrue(output.text.length <= 2_400)
            found += output.json().passages().map { it.string("document") }
            cursor = output.json().string("next")
        } while (cursor != null)

        assertEquals<List<String?>>(ids, found)
    }

    @Test
    fun `a tool is offered only for what the index says it can do`() {
        fun offered(vararg abilities: PassageAbility): Map<String, String> {
            val search = object : PassageSearch by index {
                override val abilities = abilities.toSet()
            }
            val tools = ToolsBuilder<User>().apply { searchTools(search, "the user's contracts", scopeOf = scopeOfUser) }.build()
            return tools.associate { it.name to it.description } + ("prompt" to searchToolsPrompt(search))
        }
        val optional = mapOf(
            "find_text" to PassageAbility.FindText,
            "list_documents" to PassageAbility.ListDocuments,
            "read_at" to PassageAbility.FetchAt,
        )

        val none = offered()
        assertEquals(setOf("search", "read_passage", "prompt"), none.keys)
        for (name in optional.keys) assertTrue(none.values.none { name in it }, "$name is named and not there: $none")
        for ((name, ability) in optional) {
            val one = offered(ability)
            assertEquals(none.keys + name, one.keys)
            assertContains(one.getValue("prompt"), "$name.")
        }
        assertEquals(none.keys + optional.keys, offered(*PassageAbility.entries.toTypedArray()).keys)
    }

    @Test
    fun `the application chooses which tools of the index the model gets`() {
        fun offered(search: PassageSearch, abilities: Set<PassageAbility>? = null): Map<String, String> {
            val tools = ToolsBuilder<User>().apply {
                if (abilities == null) {
                    searchTools(search, "the user's contracts", scopeOf = scopeOfUser)
                } else {
                    searchTools(search, "the user's contracts", abilities = abilities, scopeOf = scopeOfUser)
                }
            }.build()
            val prompt = if (abilities == null) searchToolsPrompt(search) else searchToolsPrompt(search, abilities = abilities)
            return tools.associate { it.name to it.description } + ("prompt" to prompt)
        }
        val optional = mapOf(
            "find_text" to PassageAbility.FindText,
            "list_documents" to PassageAbility.ListDocuments,
            "read_at" to PassageAbility.FetchAt,
        )
        val ranked = object : PassageSearch by index {
            override val abilities = emptySet<PassageAbility>()
        }

        val all = offered(index)
        assertEquals(setOf("search", "read_passage", "prompt") + optional.keys, all.keys)
        assertEquals(all, offered(index, index.abilities))
        val two = offered(index, emptySet())
        assertEquals(offered(ranked), two, "an empty set gives what an index without abilities gives")
        for ((name, ability) in optional) {
            val one = offered(index, setOf(ability))
            assertEquals(two.keys + name, one.keys)
            assertContains(one.getValue("prompt"), "$name.")
            for (other in optional.keys - name) assertTrue(one.values.none { other in it }, "$other is named and not there: $one")
        }
        val place = ToolsBuilder<User>()
            .apply { searchTools(index, "the user's contracts", abilities = setOf(PassageAbility.FetchAt), scopeOf = scopeOfUser) }.build()
        assertContains(searchToolsContract(index, abilities = setOf(PassageAbility.FetchAt)).card(place), "search, read_passage, read_at: read")
    }

    @Test
    fun `an ability that the index does not have is refused when the tools are registered`() {
        class ExactOnly : PassageSearch by index {
            override val abilities = setOf(PassageAbility.FindText)
        }
        val search = ExactOnly()
        val asked = setOf(PassageAbility.FindText, PassageAbility.FetchAt)

        val refused = listOf(
            assertFailsWith<KaitConfigurationException> {
                ToolsBuilder<User>().apply { searchTools(search, "the user's contracts", abilities = asked, scopeOf = scopeOfUser) }
            },
            assertFailsWith<KaitConfigurationException> { searchToolsPrompt(search, abilities = asked) },
            assertFailsWith<KaitConfigurationException> { searchToolsContract(search, abilities = asked) },
        )

        for (failure in refused) {
            assertEquals("KAIT-E280", failure.code)
            val message = failure.message.orEmpty()
            assertContains(message, "PassageAbility.FetchAt, which ExactOnly does not have: its abilities are PassageAbility.FindText.")
            assertContains(message, "Pass a part of search.abilities")
        }
        assertEquals(
            listOf("search", "read_passage", "find_text"),
            ToolsBuilder<User>().apply { searchTools(search, "the user's contracts", scopeOf = scopeOfUser) }.build().map { it.name },
        )
    }

    @Test
    fun `the search says what it cannot tell and names the tool that can`() = runTest {
        put("lease", "The rent is 900.")
        val model = FakeModel.ofSteps(FakeStep.toolCall("search", """{"query":"garage"}"""), FakeStep.reply("done"))

        val empty = agentOver(index, model).invoke("garage?", User("acme")).outputs().single()

        val description = model.requests.first().tools.first { it.name == "search" }.description
        assertContains(description, "It ranks and does not enumerate")
        assertContains(description, "use find_text")
        assertContains(empty.json().string("note")!!, "find_text")
    }

    @Test
    fun `the prompt follows the tool names in a few lines`() {
        val prompt = searchToolsPrompt(index, "a_search", "b_read", "c_find", "d_list", "e_at")

        assertEquals(6, prompt.lines().size, prompt)
        for (name in listOf("a_search", "b_read", "c_find", "d_list", "e_at")) assertContains(prompt, name)
    }

    /** Returns what it is given, whatever the scope. */
    private class Fixed(
        private val found: PassageMatches = PassageMatches(emptyList(), 0),
        private val at: List<Passage> = emptyList(),
        private val documents: List<IndexedDocument> = emptyList(),
    ) : PassageSearch {
        override val abilities = PassageAbility.entries.toSet()

        override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?) = PassagePage(emptyList())

        override suspend fun fetch(id: String, scope: SearchScope): Passage? = null

        override suspend fun findText(terms: List<String>, scope: SearchScope, limit: Int, cursor: String?, documentIds: Set<String>?) = found

        override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?) = at

        override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?) = DocumentPage(documents)
    }
}

class PassageMatchesTest {
    private val scope = SearchScope("tenant" to "acme")
    private val passage = Passage("a#0", "a", "page 1", "text", scope)

    @Test
    fun `a page that contradicts its total cannot be made`() {
        assertFailsWith<IllegalArgumentException> { PassageMatches(emptyList(), 3) }
        assertFailsWith<IllegalArgumentException> { PassageMatches(emptyList(), 0, "next") }
        assertFailsWith<IllegalArgumentException> { PassageMatches(listOf(passage), 0) }
        assertFailsWith<IllegalArgumentException> { PassageMatches(emptyList(), 0).withTotalIsAtLeast(true) }
        assertEquals(0, PassageMatches(listOf(passage.withCitable(false)), 0).total)
    }

    @Test
    fun `copies change one value and keep the others`() {
        val page = PassageMatches(listOf(passage), 5, "next").withTotalIsAtLeast(true)
        assertEquals(page, page.withTotal(6).withTotal(5).withNextCursor(null).withNextCursor("next").withPassages(listOf(passage)))
        assertTrue(page.withTotal(6).totalIsAtLeast)
        val document = IndexedDocument("a", 2, scope).withName("Lease").withFirstLocator("page 1")
        assertEquals(document, document.withId("b").withId("a").withPassageCount(1).withPassageCount(2).withScope(scope))
        assertEquals("Lease", document.withId("b").name)
        assertFailsWith<IllegalArgumentException> { document.withPassageCount(0) }
        assertFailsWith<IllegalArgumentException> { DocumentPage(emptyList(), "next") }
    }
}
