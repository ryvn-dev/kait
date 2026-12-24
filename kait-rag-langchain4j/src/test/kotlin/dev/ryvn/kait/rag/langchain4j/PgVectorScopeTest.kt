@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.document.Metadata
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.store.embedding.pgvector.MetadataStorageMode
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.SearchScope
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private val acme = SearchScope("tenant" to "acme")
private val globex = SearchScope("tenant" to "globex")
private val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")

private fun pages(vararg texts: String) = texts.mapIndexed { i, text -> DocumentPart(text, "page ${i + 1}") }

/** A word of letters only for each number, the same one every time. */
private fun words(n: Int): String = buildString {
    var rest = n * 7_919 + 13
    repeat(5) { append('a' + rest % 26); rest /= 26 }
}

private suspend fun LangChain4jDocumentIndex.texts(query: String, scope: SearchScope) =
    search(query, scope, limit = 20).passages.map { it.text }

/**
 * The module's own scope tests over `PgVectorEmbeddingStore`: two tenants, replacing, deleting, the window of a cursor
 * and a store something else filled, in a table that also holds a large tenant whose passages rank above the others.
 */
abstract class PgVectorScope(private val mode: MetadataStorageMode) {
    private val nothing = PassagePage(emptyList()).withMayBeIncomplete(!PgVectorDatabase.exact)

    @BeforeTest
    fun database() {
        PgVectorDatabase.assumeAvailable()
    }

    /** A new index object over the table with the large tenant, as a process that just started has. */
    private fun index(table: String = PgVectorDatabase.tableWithBulk(mode), minScore: Double = 0.0, maxMatches: Int = 50) =
        LangChain4jDocumentIndex(
            PgVectorDatabase.store(table, mode),
            SpreadModel(),
            minScore = minScore,
            maxMatches = maxMatches,
            searchesEveryPassage = PgVectorDatabase.exact,
        )

    @Test
    fun `a small tenant's passage is found by search, fetch and fetchAt although a large tenant's passages rank above it`(): Unit = runBlocking {
        val index = index()
        val stored = index.put(
            "lease.pdf",
            pages("Rent due.", "The notice period of this lease is thirty days from the first of the month."),
            acme,
        )

        val found = index.search("notice period thirty days", acme, limit = 10).passages

        assertEquals(stored.toSet(), found.toSet(), "search: ${PgVectorDatabase.BULK} passages of another tenant are in the table, ${PgVectorDatabase.NEAR} of them closer")
        assertEquals(stored[1], found.first())
        stored.forEach { assertEquals(it, index.fetch(it.id, acme), "fetch of ${it.id}") }
        assertEquals(listOf(stored[0]), index.fetchAt("page 1", acme, limit = 5), "fetchAt page 1")
        assertEquals(listOf(stored[1]), index.fetchAt("page 2", acme, limit = 5, documentIds = setOf("lease.pdf")), "fetchAt page 2")
    }

    @Test
    fun `a text that many documents of two tenants share is found in each document of the caller`(): Unit = runBlocking {
        val index = index()
        val clause = "The tenant may end the lease with thirty days notice."
        val ours = (1..30).map { index.put("lease-$it.pdf", pages(clause), acme).single() }
        repeat(30) { index.put("lease-${it + 1}.pdf", pages(clause), globex) }

        val found = index.search("end the lease", acme, limit = 50).passages

        assertEquals(ours.map { it.documentId }.toSet(), found.map { it.documentId }.toSet(), "60 passages have one vector")
        ours.forEach { assertEquals(it, index.fetch(it.id, acme), "fetch of ${it.id}") }
        assertEquals(30, index.fetchAt("page 1", acme, limit = 50).size)
    }

    @Test
    fun `each of 200 passages of a small tenant is read by its id and found by its own text beside a large tenant`(): Unit = runBlocking {
        val index = index()
        val stored = (1..200).map { n ->
            index.put("note-$n.pdf", pages("Note ${words(n)} about ${words(n + 500)} and ${words(n + 1_000)}."), acme).single()
        }

        val unread = stored.filter { index.fetch(it.id, acme) != it }.map { it.documentId }
        val unfound = stored.filter { it !in index.search(it.text, acme, limit = 5).passages }.map { it.documentId }

        assertEquals(emptyList(), unread, "passages that exist and that fetch did not return")
        assertEquals(emptyList(), unfound, "passages that a search for their own text did not return")
    }

    @Test
    fun `the large tenant finds its own passages and none of a small one`(): Unit = runBlocking {
        val index = index()
        index.put("lease.pdf", pages("notice period thirty days"), acme)

        val page = index.search("notice period thirty days", PgVectorDatabase.bulk, limit = 20)

        assertEquals(20, page.passages.size)
        assertEquals(setOf(PgVectorDatabase.bulk), page.passages.map { it.scope }.toSet())
        assertNotNull(page.nextCursor)
    }

    @Test
    fun `put replaces the document of its own scope only`(): Unit = runBlocking {
        val index = index()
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
    fun `the same document put twice is found once and keeps its ids`(): Unit = runBlocking {
        val index = index()

        val first = index.put("lease.pdf", pages("The rent is 900 euros."), acme)
        val second = index.put("lease.pdf", pages("The rent is 900 euros."), acme)

        assertEquals(first, second)
        assertEquals(first, index.search("rent", acme, limit = 5).passages)
    }

    @Test
    fun `two scopes never share a row of the store`(): Unit = runBlocking {
        val table = PgVectorDatabase.tableWithBulk(mode)
        val index = index(table)

        for (scope in listOf(acme, globex, acme)) index.put("lease.pdf", pages("The rent is 900 euros."), scope)

        assertEquals(2, PgVectorDatabase.count("SELECT count(*) FROM $table WHERE text NOT LIKE '% bulk'"))
    }

    @Test
    fun `remove deletes the document wherever the scope admits it and nowhere else`(): Unit = runBlocking {
        val index = index()
        for (scope in listOf(acme, acmeNorth, globex)) index.put("lease.pdf", pages("The rent is 900 euros."), scope)
        index.put("annex.pdf", pages("The rent rises each year."), acme)

        index.remove("lease.pdf", acme)

        assertEquals(listOf("annex.pdf"), index.search("rent", acme, limit = 5).passages.map { it.documentId })
        assertEquals(listOf("lease.pdf"), index.search("rent", globex, limit = 5).passages.map { it.documentId })
    }

    @Test
    fun `nothing stored yet and nothing in the scope are empty pages`(): Unit = runBlocking {
        val table = PgVectorDatabase.emptyTable(mode)

        assertEquals(nothing, index(table).search("rent", acme, limit = 5))
        index(table).put("lease.pdf", pages("The rent is 1500 euros."), globex)
        val restarted = index(table)
        assertEquals(nothing, restarted.search("rent", acme, limit = 5))
        assertEquals(emptyList<Passage>(), restarted.fetchAt("page 1", acme, limit = 5))
        assertEquals(emptyList<Passage>(), restarted.fetchAt("page 1", globex, limit = 5, documentIds = emptySet()))
        assertNull(restarted.fetch("lease.pdf#0-000000000000", acme))
        assertEquals(nothing, index().search("rent", acme, limit = 5), "beside a large tenant")
    }

    @Test
    fun `a store that something else filled is refused instead of found empty`(): Unit = runBlocking {
        val table = PgVectorDatabase.emptyTable(mode)
        val segments = listOf(TextSegment.from("The rent is 900 euros.", Metadata.from("tenant", "acme")))
        PgVectorDatabase.store(table, mode).addAll(SpreadModel().embedAll(segments).content(), segments)

        val refusal = assertFailsWith<KaitConfigurationException> { index(table).search("rent", acme, limit = 5) }
        assertEquals("KAIT-E261", refusal.code, refusal.message)
        assertEquals("KAIT-E261", assertFailsWith<KaitConfigurationException> { index(table).fetchAt("page 1", acme, limit = 5) }.code)
        assertContains(refusal.message.orEmpty(), "put")

        index(table).put("lease.pdf", pages("The rent is 1500 euros."), globex)
        assertEquals(emptyList(), index(table).texts("rent", acme), "a store that holds both")
    }

    @Test
    fun `a hit of one scope cannot be read under another`(): Unit = runBlocking {
        val index = index()
        index.put("lease.pdf", pages("The rent is 1500 euros."), globex)
        val hit = index.search("rent", globex, limit = 5).passages.single()

        assertNull(index.fetch(hit.id, acme))
        assertNull(index.fetch(hit.id, SearchScope("tenant" to "globex", "project" to "north")))
        assertEquals(hit, index.fetch(hit.id, globex))
    }

    @Test
    fun `pages read one window of matches and the last one ends there`(): Unit = runBlocking {
        val index = index(maxMatches = 3)
        val passages = index.put("lease.pdf", pages("The rent one.", "The rent two.", "The rent three."), acme)

        val first = index.search("the rent", acme, limit = 2)
        val second = index.search("the rent", acme, limit = 2, assertNotNull(first.nextCursor))

        assertEquals(passages.toSet(), (first.passages + second.passages).toSet())
        assertEquals(listOf(2, 1), listOf(first, second).map { it.passages.size })
        assertNull(second.nextCursor, "the store has no fourth match")
    }

    @Test
    fun `a page after the window fails and does not say that there is no more`(): Unit = runBlocking {
        val index = index(maxMatches = 3)
        index.put("lease.pdf", pages("The rent one.", "The rent two.", "The rent three.", "The rent four."), acme)

        val page = index.search("the rent", acme, limit = 20)
        val refusal = assertFailsWith<ToolException> { index.search("the rent", acme, limit = 20, assertNotNull(page.nextCursor)) }

        assertEquals(3, page.passages.size)
        assertContains(refusal.message.orEmpty(), "3 best matches")
    }

    @Test
    fun `a page of matches deleted meanwhile is empty`(): Unit = runBlocking {
        val index = index()
        index.put("lease.pdf", pages("The rent one.", "The rent two."), acme)
        val cursor = assertNotNull(index.search("the rent", acme, limit = 1).nextCursor)

        index.remove("lease.pdf", acme)

        assertEquals(nothing, index.search("the rent", acme, limit = 1, cursor))
    }

    @Test
    fun `minScore leaves out far matches of a search and never a read by id or place`(): Unit = runBlocking {
        val index = index(minScore = 0.9)
        val passage = index.put("lease.pdf", pages("The rent is 900 euros."), acme).single()

        assertEquals(listOf(passage), index.search("The rent is 900 euros.", acme, limit = 5).passages)
        assertEquals(emptyList(), index.texts("parking garage", acme))
        assertEquals(passage, index.fetch(passage.id, acme))
        assertEquals(listOf(passage), index.fetchAt("page 1", acme, limit = 5))
    }
}

class PgVectorJsonScopeTest : PgVectorScope(MetadataStorageMode.COMBINED_JSON)

class PgVectorJsonbScopeTest : PgVectorScope(MetadataStorageMode.COMBINED_JSONB)

class PgVectorColumnsScopeTest : PgVectorScope(MetadataStorageMode.COLUMN_PER_KEY)
