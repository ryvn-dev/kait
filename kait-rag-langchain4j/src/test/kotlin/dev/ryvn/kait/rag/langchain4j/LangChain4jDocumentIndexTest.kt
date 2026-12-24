@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.document.Metadata
import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.exception.UnsupportedFeatureException
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.output.Response
import dev.langchain4j.store.embedding.EmbeddingMatch
import dev.langchain4j.store.embedding.EmbeddingSearchResult
import dev.langchain4j.store.embedding.EmbeddingStore
import dev.langchain4j.store.embedding.filter.Filter
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.searchTools
import dev.ryvn.kait.rag.sources
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class User(val tenant: String)

private val acme = SearchScope("tenant" to "acme")
private val globex = SearchScope("tenant" to "globex")
private val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")

private fun indexOver(store: EmbeddingStore<TextSegment>, minScore: Double = 0.0, maxMatches: Int = 50) =
    LangChain4jDocumentIndex(store, WordModel(), minScore = minScore, maxMatches = maxMatches, searchesEveryPassage = true)

private fun pages(vararg texts: String) = texts.mapIndexed { i, text -> DocumentPart(text, "page ${i + 1}") }

private fun found(vararg segments: TextSegment) =
    EmbeddingSearchResult(segments.map { EmbeddingMatch(0.9, "row", Embedding.from(floatArrayOf(1f)), it) })

private fun agentOver(index: LangChain4jDocumentIndex, model: FakeModel) = createAgent<User> {
    this.model = model
    tools { searchTools(index, about = "the user's contracts") { user -> SearchScope("tenant" to user.tenant) } }
}

private suspend fun LangChain4jDocumentIndex.texts(query: String, scope: SearchScope) =
    search(query, scope, limit = 20).passages.map { it.text }

private suspend fun refused(code: String, call: suspend () -> Any?): KaitConfigurationException =
    assertFailsWith<KaitConfigurationException> { call() }.also { assertEquals(code, it.code, it.message) }

class LangChain4jDocumentIndexTest {

    @Test
    fun `the store gets the whole scope with every search, page, read by id and read by place`() = runTest {
        val store = RecordingStore()
        val index = indexOver(store)
        index.put("lease.pdf", pages("The rent is due monthly.", "The rent is 900 euros."), acmeNorth)

        val first = index.search("rent", acmeNorth, limit = 1)
        index.search("rent", acmeNorth, limit = 1, assertNotNull(first.nextCursor))
        index.fetch(first.passages.single().id, acmeNorth)
        index.fetchAt("page 1", acmeNorth, limit = 5, documentIds = setOf("lease.pdf"))

        assertEquals(4, store.requests.size)
        for (request in store.requests) {
            val filter = assertNotNull(request.filter())
            val admitted = store.segments.map { it.metadata() }.filter(filter::test)
            assertTrue(admitted.isNotEmpty(), "$filter")
            for (metadata in admitted) {
                assertFalse(filter.test(metadata.copy().put("kait_scope_tenant", "globex")), "another tenant passes $filter")
                assertFalse(filter.test(metadata.copy().put("kait_scope_project", "south")), "another project passes $filter")
                assertFalse(filter.test(metadata.copy().remove("kait_scope_project")), "no project passes $filter")
            }
        }
    }

    @Test
    fun `a store that drops the filter fails every read and none of its hits comes back`() = runTest {
        val index = indexOver(FilterDroppingStore())
        index.put("ours.pdf", pages("Our rent is 900 euros."), acme)
        val theirs = index.put("theirs.pdf", pages("Their rent is 1500 euros."), globex).single()

        val refusal = refused("KAIT-E260") { index.search("rent", acme, limit = 5) }
        refused("KAIT-E260") { index.fetch(theirs.id, acme) }
        refused("KAIT-E260") { index.fetchAt("page 9", acme, limit = 5) }

        assertContains(refusal.message.orEmpty(), "Use a store")
        assertFalse("1500" in refusal.message.orEmpty())
    }

    // Not runTest, here and below with an agent: its clock jumps to the run timeout while the store has a real thread.
    @Test
    fun `a store that drops the filter ends the run before the model reads a result`(): Unit = runBlocking {
        val index = indexOver(FilterDroppingStore())
        index.put("theirs.pdf", pages("Their rent is 1500 euros."), globex)
        val model = FakeModel.ofSteps(FakeStep.toolCall("search", """{"query":"rent"}"""), FakeStep.reply("No contract says so."))

        refused("KAIT-E260") { agentOver(index, model).invoke("What is the rent?", User("acme")) }

        assertEquals(1, model.requests.size)
    }

    @Test
    fun `the model reads that the pages ended and the run goes on`(): Unit = runBlocking {
        val index = indexOver(InMemoryEmbeddingStore(), maxMatches = 1)
        index.put("lease.pdf", pages("The rent one.", "The rent two."), acme)
        val cursor = assertNotNull(index.search("the rent", acme, limit = 5).nextCursor)
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"the rent","cursor":"$cursor"}"""),
            FakeStep.reply("There may be more."),
        )

        val output = agentOver(index, model).invoke("List every rent.", User("acme")).messages
            .filterIsInstance<Message.ToolOutput>().single()

        assertTrue(output.isError)
        assertContains(output.text, "more passages may match")
    }

    @Test
    fun `a store that refuses a filter fails the search with the fix and its own exception as the cause`() = runTest {
        for (refusal in listOf(UnsupportedFeatureException("no filters"), UnsupportedOperationException("no filters"))) {
            val index = indexOver(ScriptedStore { throw refusal })

            val failure = refused("KAIT-E260") { index.search("rent", acme, limit = 5) }

            assertSame(refusal, failure.cause)
            assertContains(failure.message.orEmpty(), "Use a store")
        }
    }

    @Test
    fun `an agent finds its user's passage and cites it`(): Unit = runBlocking {
        val index = indexOver(InMemoryEmbeddingStore())
        val ours = index.put("lease.pdf", pages("The rent is 900 euros."), acme).single()
        index.put("lease.pdf", pages("The rent is 1500 euros."), globex)
        val model = FakeModel.ofSteps(FakeStep.toolCall("search", """{"query":"rent"}"""), FakeStep.reply("900 euros."))

        val result = agentOver(index, model).invoke("What is the rent?", User("acme"))

        assertEquals(listOf(ours.id to "page 1"), result.sources().map { it.passageId to it.locator })
        assertFalse(result.messages.filterIsInstance<Message.ToolOutput>().any { "1500" in it.text })
    }

    @Test
    fun `the model is offered a read by place, which gives a long page in its order, and no exact search or list`(): Unit = runBlocking {
        val index = LangChain4jDocumentIndex(InMemoryEmbeddingStore(), WordModel(), chunkChars = 60, overlapChars = 0)
        val words = listOf("rent", "garage", "deposit", "notice")
        val page = index.put("lease.pdf", pages((0 until 12).joinToString("\n") { "Rule $it is about the ${words[it % 4]} of the flat." }), acme)
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("read_at", """{"document":"lease.pdf","locator":"page 1"}"""),
            FakeStep.reply("Twelve rules."),
        )

        val result = agentOver(index, model).invoke("What does page 1 say?", User("acme"))

        assertEquals(12, page.size)
        assertEquals(page, index.fetchAt("page 1", acme, limit = 20))
        assertEquals(page.map { it.id }, result.sources().map { it.passageId })
        assertEquals(listOf("search", "read_passage", "read_at"), model.requests.first().tools.map { it.name })
    }

    @Test
    fun `put replaces the document of its own scope only`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        val old = index.put("lease.pdf", pages("The rent is 900 euros.", "The notice is one month."), acme)
        index.put("lease.pdf", pages("The rent is 1500 euros."), globex)
        index.put("lease.pdf", pages("The rent in the north is 700 euros."), acmeNorth)

        val new = index.put("lease.pdf", pages("The rent is 950 euros."), acme)

        assertEquals(setOf("The rent is 950 euros.", "The rent in the north is 700 euros."), index.texts("rent", acme).toSet())
        assertEquals(listOf("The rent is 1500 euros."), index.texts("rent", globex))
        assertNull(index.fetch(old[1].id, acme), "an id of the old version")
        assertEquals(new.single(), index.fetch(new.single().id, acme))
    }

    @Test
    fun `the same document put twice is found once and keeps its ids`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())

        val first = index.put("lease.pdf", pages("The rent is 900 euros."), acme)
        val second = index.put("lease.pdf", pages("The rent is 900 euros."), acme)

        assertEquals(first, second)
        assertEquals(first, index.search("rent", acme, limit = 5).passages)
    }

    @Test
    fun `two scopes never share a row of the store`() = runTest {
        val ids = mutableListOf<String>()
        val store = object : InMemoryEmbeddingStore<TextSegment>() {
            override fun addAll(rows: List<String>, embeddings: List<Embedding>, embedded: List<TextSegment>) {
                ids += rows
                super.addAll(rows, embeddings, embedded)
            }
        }
        val index = indexOver(store)

        for (scope in listOf(acme, globex, acme)) index.put("lease.pdf", pages("The rent is 900 euros."), scope)

        assertNotEquals(ids[0], ids[1])
        assertEquals(ids[0], ids[2])
        ids.forEach { java.util.UUID.fromString(it) }
    }

    @Test
    fun `remove deletes the document wherever the scope admits it and nowhere else`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        for (scope in listOf(acme, acmeNorth, globex)) index.put("lease.pdf", pages("The rent is 900 euros."), scope)
        index.put("annex.pdf", pages("The rent rises each year."), acme)

        index.remove("lease.pdf", acme)

        assertEquals(listOf("annex.pdf"), index.search("rent", acme, limit = 5).passages.map { it.documentId })
        assertEquals(listOf("lease.pdf"), index.search("rent", globex, limit = 5).passages.map { it.documentId })
    }

    @Test
    fun `a store that cannot remove by a filter is refused before anything is added`() = runTest {
        val store = object : RecordingStore() {
            override fun removeAll(filter: Filter): Unit = throw UnsupportedFeatureException("Not supported yet.")
        }

        refused("KAIT-E260") { indexOver(store).put("lease.pdf", pages("The rent is 900 euros."), acme) }

        assertEquals(emptyList(), store.segments)
    }

    @Test
    fun `a failed embedding leaves the old version in the store`() = runTest {
        val store = InMemoryEmbeddingStore<TextSegment>()
        indexOver(store).put("lease.pdf", pages("The rent is 900 euros."), acme)
        val short = object : EmbeddingModel {
            override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> = Response.from(emptyList())
        }
        val down = object : EmbeddingModel {
            override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> = throw IllegalStateException("model down")
        }

        for (model in listOf(short, down)) {
            assertFailsWith<IllegalStateException> {
                LangChain4jDocumentIndex(store, model).put("lease.pdf", pages("The rent is 950 euros."), acme)
            }
        }

        assertEquals(listOf("The rent is 900 euros."), indexOver(store).texts("rent", acme))
    }

    @Test
    fun `a document without text is refused and the old version stays`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        index.put("lease.pdf", pages("The rent is 900 euros."), acme)

        assertFailsWith<IllegalArgumentException> { index.put("lease.pdf", pages(" "), acme) }

        assertEquals(listOf("The rent is 900 euros."), index.texts("rent", acme))
    }

    @Test
    fun `nothing stored yet and nothing in the scope are empty pages`() = runTest {
        val store = InMemoryEmbeddingStore<TextSegment>()

        assertEquals(PassagePage(emptyList()), indexOver(store).search("rent", acme, limit = 5))
        indexOver(store).put("lease.pdf", pages("The rent is 1500 euros."), globex)
        val restarted = indexOver(store)
        assertEquals(PassagePage(emptyList()), restarted.search("rent", acme, limit = 5))
        assertEquals(emptyList<Passage>(), restarted.fetchAt("page 1", acme, limit = 5))
        assertEquals(emptyList<Passage>(), restarted.fetchAt("page 1", globex, limit = 5, documentIds = emptySet()))
        assertNull(restarted.fetch("lease.pdf#0-000000000000", acme))
    }

    @Test
    fun `a store that is not declared to search every passage has its pages marked and the model reads it`(): Unit = runBlocking {
        val index = LangChain4jDocumentIndex(InMemoryEmbeddingStore(), WordModel())
        index.put("lease.pdf", pages("The rent one.", "The rent two."), acme)
        val model = FakeModel.ofSteps(FakeStep.toolCall("search", """{"query":"rent"}"""), FakeStep.reply("done"))

        val first = index.search("the rent", acme, limit = 1)
        val nothing = index.search("the rent", globex, limit = 1)
        val output = agentOver(index, model).invoke("rent?", User("globex")).messages.filterIsInstance<Message.ToolOutput>().single()

        assertTrue(first.mayBeIncomplete)
        assertTrue(index.search("the rent", acme, limit = 1, first.nextCursor).mayBeIncomplete)
        assertEquals(PassagePage(emptyList()).withMayBeIncomplete(true), nothing)
        assertFalse(output.isError)
        assertContains(output.text, "the index may not have looked at every passage")
        assertFalse("search finished" in output.text, output.text)
    }

    @Test
    fun `a failure of the store or the model is thrown and is not an empty page`() = runTest {
        val storeDown = indexOver(ScriptedStore { throw IllegalStateException("store down") })
        assertContains(assertFailsWith<IllegalStateException> { storeDown.search("rent", acme, limit = 5) }.message.orEmpty(), "store down")
        assertFailsWith<IllegalStateException> { storeDown.fetch("lease.pdf#0-000000000000", acme) }
        assertFailsWith<IllegalStateException> { storeDown.fetchAt("page 1", acme, limit = 5) }

        val modelDown = LangChain4jDocumentIndex(
            InMemoryEmbeddingStore(),
            object : EmbeddingModel {
                override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> = throw IllegalStateException("model down")
            },
        )
        assertFailsWith<IllegalStateException> { modelDown.search("rent", acme, limit = 5) }
    }

    @Test
    fun `a store that something else filled is refused instead of found empty`() = runTest {
        val store = InMemoryEmbeddingStore<TextSegment>()
        val segments = listOf(TextSegment.from("The rent is 900 euros.", Metadata.from("tenant", "acme")))
        store.addAll(WordModel().embedAll(segments).content(), segments)

        val refusal = refused("KAIT-E261") { indexOver(store).search("rent", acme, limit = 5) }
        refused("KAIT-E261") { indexOver(store).fetchAt("page 1", acme, limit = 5) }
        assertContains(refusal.message.orEmpty(), "put")

        indexOver(store).put("lease.pdf", pages("The rent is 1500 euros."), globex)
        assertEquals(emptyList(), indexOver(store).texts("rent", acme), "a store that holds both")
    }

    @Test
    fun `a segment with metadata that is missing or of another type fails the call`() = runTest {
        val whole = mapOf(
            "kait_format" to "1",
            "kait_id" to "a#0-1",
            "kait_document" to "a",
            "kait_locator" to "page 1",
            "kait_scope" to "tenant=1:7",
            "kait_scope_tenant" to "7",
        )
        val seven = SearchScope("tenant" to "7")
        suspend fun search(metadata: Map<String, Any>) =
            indexOver(ScriptedStore { found(TextSegment.from("The rent.", Metadata.from(metadata))) }).search("rent", seven, limit = 5)

        assertEquals("a#0-1", search(whole).passages.single().id)
        assertContains(refused("KAIT-E261") { search(whole + ("kait_scope_tenant" to 7)) }.message.orEmpty(), "kait_scope_tenant")
        assertContains(refused("KAIT-E261") { search(whole + ("kait_id" to 7L)) }.message.orEmpty(), "kait_id")
        assertContains(refused("KAIT-E261") { search(whole - "kait_locator") }.message.orEmpty(), "kait_locator")
        refused("KAIT-E261") { search(whole + ("kait_document" to "x".repeat(300))) }
        refused("KAIT-E260") { search(whole - "kait_scope_tenant") }
    }

    @Test
    fun `a hit of one scope cannot be read under another`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        index.put("lease.pdf", pages("The rent is 1500 euros."), globex)
        val hit = index.search("rent", globex, limit = 5).passages.single()

        assertNull(index.fetch(hit.id, acme))
        assertNull(index.fetch(hit.id, SearchScope("tenant" to "globex", "project" to "north")))
        assertEquals(hit, index.fetch(hit.id, globex))
    }

    @Test
    fun `pages read one window of matches and the last one ends there`() = runTest {
        val store = RecordingStore()
        val index = indexOver(store, maxMatches = 3)
        val passages = index.put("lease.pdf", pages("The rent one.", "The rent two.", "The rent three."), acme)

        val first = index.search("the rent", acme, limit = 2)
        val second = index.search("the rent", acme, limit = 2, assertNotNull(first.nextCursor))

        assertEquals(passages.toSet(), (first.passages + second.passages).toSet())
        assertEquals(listOf(2, 1), listOf(first, second).map { it.passages.size })
        assertNull(second.nextCursor, "the store has no fourth match")
        assertEquals(1, store.requests.map { it.maxResults() }.distinct().size, "a store orders ties by how many it is asked for")
    }

    @Test
    fun `a page after the window fails and does not say that there is no more`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore(), maxMatches = 3)
        index.put("lease.pdf", pages("The rent one.", "The rent two.", "The rent three.", "The rent four."), acme)

        val page = index.search("the rent", acme, limit = 20)
        val refusal = assertFailsWith<ToolException> { index.search("the rent", acme, limit = 20, assertNotNull(page.nextCursor)) }

        assertEquals(3, page.passages.size)
        assertContains(refusal.message.orEmpty(), "3 best matches")
    }

    @Test
    fun `a page of matches deleted meanwhile is empty`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        index.put("lease.pdf", pages("The rent one.", "The rent two."), acme)
        val cursor = assertNotNull(index.search("the rent", acme, limit = 1).nextCursor)

        index.remove("lease.pdf", acme)

        assertEquals(PassagePage(emptyList()), index.search("the rent", acme, limit = 1, cursor))
    }

    @Test
    fun `minScore leaves out far matches of a search and never a read by id or place`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore(), minScore = 0.9)
        val passage = index.put("lease.pdf", pages("The rent is 900 euros."), acme).single()

        assertEquals(listOf(passage), index.search("The rent is 900 euros.", acme, limit = 5).passages)
        assertEquals(emptyList(), index.texts("parking garage", acme))
        assertEquals(passage, index.fetch(passage.id, acme))
        assertEquals(listOf(passage), index.fetchAt("page 1", acme, limit = 5))
    }

    @Test
    fun `a scope key that some stores cannot filter by is refused at every call`() = runTest {
        val index = indexOver(InMemoryEmbeddingStore())
        val dotted = SearchScope("tenant.id" to "acme")

        val calls = listOf<suspend () -> Any?>(
            { index.put("lease.pdf", pages("The rent."), dotted) },
            { index.search("rent", dotted, limit = 5) },
            { index.fetch("lease.pdf#0-000000000000", dotted) },
            { index.fetchAt("page 1", dotted, limit = 5) },
            { index.remove("lease.pdf", dotted) },
        )

        for (call in calls) {
            assertContains(assertFailsWith<IllegalArgumentException> { call() }.message.orEmpty(), "letters, digits and underscores")
        }
    }

    @Test
    fun `settings and limits outside their range are refused`() = runTest {
        for (minScore in listOf(-0.1, 1.1, Double.NaN)) {
            assertFailsWith<IllegalArgumentException>("$minScore") { indexOver(InMemoryEmbeddingStore(), minScore = minScore) }
        }
        for (maxMatches in listOf(0, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException>("$maxMatches") { indexOver(InMemoryEmbeddingStore(), maxMatches = maxMatches) }
        }
        assertFailsWith<IllegalArgumentException> { indexOver(InMemoryEmbeddingStore()).search("rent", acme, limit = 0) }
        assertFailsWith<IllegalArgumentException> { indexOver(InMemoryEmbeddingStore()).fetchAt("page 1", acme, limit = 0) }
    }

    @Test
    fun `a cancelled search interrupts the store and ends as cancelled`(): Unit = runBlocking {
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val index = indexOver(
            ScriptedStore {
                started.countDown()
                try {
                    CountDownLatch(1).await(5, TimeUnit.SECONDS)
                    found()
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                    throw IllegalStateException("connection closed", e)
                }
            },
        )
        val ended = AtomicReference<Throwable>()
        val search = launch(Dispatchers.Default) {
            try {
                index.search("rent", acme, limit = 5)
            } catch (e: Throwable) {
                ended.set(e)
            }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))

        withTimeout(10.seconds) { search.cancelAndJoin() }

        assertTrue(interrupted.get(), "the thread in the store was not interrupted")
        assertIs<CancellationException>(ended.get())
    }

    @Test
    fun `a put cancelled while it writes leaves the new version whole`(): Unit = runBlocking {
        val removing = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val store = object : InMemoryEmbeddingStore<TextSegment>() {
            override fun removeAll(filter: Filter) {
                super.removeAll(filter)
                removing.countDown()
                goOn.await(5, TimeUnit.SECONDS)
            }
        }
        val put = launch(Dispatchers.Default) { indexOver(store).put("lease.pdf", pages("The rent is 950 euros."), acme) }
        assertTrue(removing.await(5, TimeUnit.SECONDS), "put did not remove the old version")

        put.cancel()
        goOn.countDown()
        withTimeout(10.seconds) { put.join() }

        assertEquals(listOf("The rent is 950 euros."), indexOver(store).texts("rent", acme))
    }
}
