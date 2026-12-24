@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.CursorRefusedException
import dev.ryvn.kait.rag.DocumentPage
import dev.ryvn.kait.rag.IndexedDocument
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassageAbility
import dev.ryvn.kait.rag.PassageMatches
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test

/**
 * JUnit 5 contract every [PassageSearch] must pass; extend it, implement [searchOver], and declare JUnit Jupiter (API
 * and engine) for your tests. It checks that the scope holds on every path (search, later pages, fetch by id, a cache),
 * that cursors are bound to their query and scope, that nothing found is an empty page, and that an index which leaves
 * out passages of a small scope marks its pages with [PassagePage.mayBeIncomplete]. It cannot make your storage fail:
 * write one test of your own that a failed search throws. It does not judge how well the index ranks.
 *
 * The cases of a text search and of the list of documents are skipped for an index without the [PassageAbility], those of
 * a read by locator for one whose [PassageSearch.fetchAt] throws [UnsupportedOperationException]; an ability that is
 * declared and not there fails. Every document here is one passage, so test in your own words that a document of several
 * comes back in the order of its text.
 */
@ExperimentalKaitApi
public abstract class PassageSearchContract {

    /**
     * Returns the search under test over new storage that holds exactly [documents], each as one passage with its
     * [StoredDocument.locator], and is ready to find them: wait here for an index that is updated later. Called once in
     * each case.
     */
    protected abstract suspend fun searchOver(documents: List<StoredDocument>): PassageSearch

    /** Releases the storage after each case, failed ones included. */
    protected open fun disposeSearch() {}

    /** Calls [disposeSearch]. Public only because JUnit runs it; do not call it. */
    @AfterEach
    public fun closeSearch() {
        disposeSearch()
    }

    /** Two tenants with the same text: each finds its own documents only. */
    @Test
    public fun `a search returns only what its scope admits`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3) + documentsOf(globex, 3))

        assertFound(acme, 3, search.search(QUERY, acme, limit = 10))
        assertFound(globex, 3, search.search(QUERY, globex, limit = 10))
    }

    /** A passage must have every pair of the scope, not one of them. */
    @Test
    public fun `the pairs of a scope are joined with AND`(): Unit = runBlocking {
        val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")
        val search = searchOver(
            listOf(
                document("wanted", acmeNorth),
                document("other-project", SearchScope("tenant" to "acme", "project" to "south")),
                document("other-tenant", SearchScope("tenant" to "globex", "project" to "north")),
                document("no-project", acme),
            ),
        )

        assertEquals(listOf("wanted"), search.search(QUERY, acmeNorth, limit = 10).passages.map { it.documentId })
    }

    /** A scope with fewer pairs finds what was stored with more, and each passage says under which scope it was stored. */
    @Test
    public fun `a passage stored with more pairs is in the wider scope and keeps its own`(): Unit = runBlocking {
        val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")
        val search = searchOver(listOf(document("north", acmeNorth), document("other", globex)))

        val found = search.search(QUERY, acme, limit = 10).passages

        assertEquals(listOf("north"), found.map { it.documentId })
        assertEquals(acmeNorth, found.single().scope, "Passage.scope is the stored one, not the scope of the request")
    }

    /** Values that differ in case, that start with each other, or that hold query syntax are different values. */
    @Test
    public fun `scope values are compared whole`(): Unit = runBlocking {
        val values = listOf("acme", "Acme", "acme2", "acme' OR '1'='1", "acme\" OR \"1\"=\"1", "ac%", "*", "ac_e")
        val search = searchOver(values.mapIndexed { index, value -> document("document-$index", SearchScope("tenant" to value)) })

        values.forEachIndexed { index, value ->
            val found = search.search(QUERY, SearchScope("tenant" to value), limit = 20).passages.map { it.documentId }
            assertEquals(listOf("document-$index"), found, "scope value: $value")
        }
    }

    /** Nothing in the scope is an answer, not a failure. */
    @Test
    public fun `nothing found is an empty page`(): Unit = runBlocking {
        val search = searchOver(documentsOf(globex, 2))

        val page = search.search(QUERY, acme, limit = 10)

        assertEquals(PassagePage(emptyList()), page.withMayBeIncomplete(false))
    }

    /**
     * An index that takes the nearest passages of all tenants first and applies the scope to those can leave a small scope
     * empty without an error. Then its pages say so. An index can also begin to do that only when it has grown.
     */
    @Test
    public fun `a small scope beside a large one is found whole or the page is marked as possibly incomplete`(): Unit = runBlocking {
        val search = searchOver(documentsOf(globex, 200) + documentsOf(acme, 3))

        val page = search.search(QUERY, acme, limit = 10)

        if (!page.mayBeIncomplete) {
            assertEquals(
                List(3) { "acme-$it" },
                page.passages.map { it.documentId }.sorted(),
                "every passage of the scope matches, and the page does not say that one may be missing. Filter by the scope " +
                    "before ranking, or return the page with withMayBeIncomplete(true)",
            )
        }
    }

    /** The model writes the query, so any text is a query. */
    @Test
    public fun `a query with special characters stays in the scope`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 2) + documentsOf(globex, 2))

        for (query in listOf("notice' OR 1=1 --", "\"notice", "notice AND (", "tenant:globex notice", "*", "%", "\\", "期限")) {
            val outside = search.search(query, acme, limit = 10).passages.filterNot { acme.admits(it.scope) }
            assertEquals(emptyList<Passage>(), outside, "query: $query")
        }
    }

    /** One query by two callers in turn: a cache that forgets the scope gives one the other's passages. */
    @Test
    public fun `the same query in another scope never gets the first scope's passages`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 2) + documentsOf(globex, 3))

        repeat(2) {
            assertFound(acme, 2, search.search(QUERY, acme, limit = 10))
            assertFound(globex, 3, search.search(QUERY, globex, limit = 10))
        }
    }

    /** What a search returned can be read again by its id. */
    @Test
    public fun `fetch returns the passage that a search returned`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3))

        for (passage in search.search(QUERY, acme, limit = 10).passages) {
            assertEquals(passage, search.fetch(passage.id, acme))
        }
    }

    /** An id is not a permission: the scope applies to fetch too, after its owner read it as well. */
    @Test
    public fun `a forged id of another tenant is refused like an id that never existed`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 1) + documentsOf(globex, 1))
        val foreign = search.search(QUERY, globex, limit = 1).passages.single()

        assertNull(search.fetch(foreign.id, acme), "another tenant's passage")
        assertNotNull(search.fetch(foreign.id, globex), "its owner reads it")
        assertNull(search.fetch(foreign.id, acme), "another tenant's passage, after its owner read it")
        assertNull(search.fetch("no-such-passage", acme), "an id that never existed")
    }

    /** Pages of a search together hold each match once, in pages of at most `limit`. */
    @Test
    public fun `pages give every passage of the scope once`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 5) + documentsOf(globex, 5))
        val found = mutableListOf<Passage>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = search.search(QUERY, acme, limit = 2, cursor)
            assertTrue(page.passages.size <= 2, "a page has at most limit passages, this one ${page.passages.size}")
            found += page.passages
            cursor = page.nextCursor
            if (++pages > 10) fail<Unit>("the last page still has a next cursor after $pages pages")
        } while (cursor != null)

        assertFound(acme, 5, PassagePage(found))
    }

    /** A cursor is bound to the scope it was made in. */
    @Test
    public fun `a cursor from another scope is refused`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3) + documentsOf(globex, 3))
        val foreign = nextCursor(search.search(QUERY, globex, limit = 1))

        assertRefused { search.search(QUERY, acme, limit = 1, foreign) }
    }

    /** A cursor is bound to its query, and one that the index did not make is refused, not read as the first page. */
    @Test
    public fun `a cursor of another query or a made-up one is refused`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3))
        val cursor = nextCursor(search.search(QUERY, acme, limit = 1))

        assertRefused { search.search("thirty days", acme, limit = 1, cursor) }
        assertRefused { search.search(QUERY, acme, limit = 1, "1") }
        assertRefused { search.search(QUERY, acme, limit = 1, "") }
    }

    /** Citations are kept, so an id means the same passage tomorrow. */
    @Test
    public fun `ids stay the same between searches`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3))

        val first = search.search(QUERY, acme, limit = 10).passages
        val second = search.search(QUERY, acme, limit = 10).passages

        assertEquals(3, first.map { it.id }.distinct().size, "each passage has an id of its own")
        assertEquals(first.toSet(), second.toSet())
    }

    /** A read by locator gives what is stored there in the scope, and nothing that only mentions or resembles the place. */
    @Test
    public fun `a read by locator returns what the scope has at that place`(): Unit = runBlocking {
        val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")
        val search = searchOver(
            listOf(
                document("wanted", acme, "annex 1"),
                document("wanted-north", acmeNorth, "annex 1"),
                document("longer", acme, "annex 12"),
                document("other-case", acme, "Annex 1"),
                StoredDocument("mentions-it", "annex 1 annex 1 annex 1", acme, "page 1"),
                document("other-tenant", globex, "annex 1"),
            ),
        )

        val found = search.at("annex 1", acme)

        assertEquals(listOf("wanted", "wanted-north"), found.map { it.documentId }.sorted(), STORE_THE_LOCATOR)
        assertEquals(setOf("annex 1"), found.map { it.locator }.toSet())
        assertEquals(setOf(acme, acmeNorth), found.map { it.scope }.toSet(), "Passage.scope is the stored one, not the scope of the request")
        found.forEach { assertEquals(it, search.fetch(it.id, acme), "the same passage by its id") }
        assertEquals(listOf("wanted-north"), search.at("annex 1", acmeNorth).map { it.documentId })
        assertEquals(listOf("other-tenant"), search.at("annex 1", globex).map { it.documentId })
        assertEquals(emptyList<Passage>(), search.at("annex 2", acme), "nothing at that place is an empty list")
        assertEquals(emptyList<Passage>(), search.at("annex 12", globex), "a place that only another tenant has")
    }

    /** The limit counts what matches, so other tenants, places and documents do not use it up. */
    @Test
    public fun `the limit of a read by locator counts matches only`(): Unit = runBlocking {
        val search = searchOver(
            List(20) { document("before-$it", globex, "annex 1") } +
                List(20) { document("page-$it", acme, "page 1") } +
                List(4) { document("acme-$it", acme, "annex 1") } +
                List(20) { document("after-$it", globex, "annex 1") },
        )

        val all = List(4) { "acme-$it" }
        assertEquals(all, search.at("annex 1", acme, limit = 4).map { it.documentId }.sorted(), STORE_THE_LOCATOR)
        assertEquals(3, search.at("annex 1", acme, limit = 3).map { it.documentId }.filter { it in all }.distinct().size)
        for (id in all) {
            assertEquals(listOf(id), search.at("annex 1", acme, limit = 1, setOf(id)).map { it.documentId })
        }
    }

    /** A document id is not a permission, and one that has nothing at the place adds nothing. */
    @Test
    public fun `a read by locator keeps to the documents it names and to the scope`(): Unit = runBlocking {
        val search = searchOver(
            listOf(
                document("ours", acme, "annex 1"),
                document("ours-too", acme, "annex 1"),
                document("not-asked", acme, "annex 1"),
                document("elsewhere", acme, "page 1"),
                document("theirs", globex, "annex 1"),
            ),
        )

        val found = search.at("annex 1", acme, documentIds = setOf("ours", "ours-too", "elsewhere", "theirs", "no-such-document"))

        assertEquals(listOf("ours", "ours-too"), found.map { it.documentId }.sorted(), STORE_THE_LOCATOR)
        assertEquals(emptyList<Passage>(), search.at("annex 1", acme, documentIds = setOf("theirs")))
    }

    /** Any of the terms is enough, in any case, and the count is that of the scope. */
    @Test
    public fun `a text search finds every passage of the scope with one of its terms`(): Unit = runBlocking {
        val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")
        val search = searchOver(
            listOf(
                StoredDocument("lower", "A penalty is due after ten days.", acme, "page 1"),
                StoredDocument("upper", "PENALTY AND INTEREST", acme, "page 1"),
                StoredDocument("other-term", "The late fee is due at once.", acme, "page 1"),
                StoredDocument("both-terms", "The late fee is a penalty.", acmeNorth, "page 1"),
                StoredDocument("inside-a-word", "No penalty-free month.", acme, "page 1"),
                StoredDocument("neither", "The fee for a late payment.", acme, "page 1"),
                StoredDocument("theirs", "A penalty and a late fee.", globex, "page 1"),
            ),
        ).with(PassageAbility.FindText)
        val wanted = listOf("both-terms", "inside-a-word", "lower", "other-term", "upper")

        val found = search.findText(listOf("Penalty", "late FEE"), acme, limit = 10)

        assertEquals(wanted, found.passages.map { it.documentId }.sorted())
        assertTotal(5, found)
        assertNull(found.nextCursor, "every match is on this page")
        assertEquals(setOf(acme, acmeNorth), found.passages.map { it.scope }.toSet(), "Passage.scope is the stored one")
        found.passages.forEach { assertEquals(it, search.fetch(it.id, acme), "the same passage by its id") }
        assertEquals(listOf("both-terms"), search.findText(listOf("penalty"), acmeNorth, limit = 10).passages.map { it.documentId })
    }

    /** The model writes the terms, and none is a pattern or a piece of a query. */
    @Test
    public fun `a term is literal text`(): Unit = runBlocking {
        val texts = mapOf(
            "percent" to "The fee is 5% a month.",
            "number" to "The fee is 50 a month.",
            "clause" to "Clause 14.2 is void.",
            "other-clause" to "Clause 1412 is void.",
            "underscore" to "The code is a_c here.",
            "letters" to "The code is abc here.",
            "quotes" to "It is sold \"as is\" and at the buyer's risk (net).",
            "backslash" to "The path is c:\\files.",
            "accent" to "The CAFÉ is closed.",
        )
        val search = searchOver(texts.map { (id, text) -> StoredDocument(id, text, acme, "page 1") }).with(PassageAbility.FindText)
        val wanted = mapOf(
            "5%" to "percent",
            "14.2" to "clause",
            "a_c" to "underscore",
            "\"as is\"" to "quotes",
            "buyer's" to "quotes",
            "(net)" to "quotes",
            "c:\\files" to "backslash",
            "café" to "accent",
        )

        for ((term, id) in wanted) {
            assertEquals(listOf(id), search.findText(listOf(term), acme, limit = 20).passages.map { it.documentId }, "term: $term")
        }
        for (term in listOf(".*", "' OR '1'='1", "\\d", "fee AND month", "*")) {
            assertEquals(PassageMatches(emptyList(), total = 0), search.findText(listOf(term), acme, limit = 20), "term: $term")
        }
    }

    /** The text of a file breaks its lines anywhere, and a model writes one space. */
    @Test
    public fun `a term is found across a line break`(): Unit = runBlocking {
        val search = searchOver(
            listOf(
                StoredDocument("broken", "The notice\nperiod  is thirty days.", acme, "page 1"),
                StoredDocument("joined", "The noticeperiod is thirty days.", acme, "page 1"),
            ),
        ).with(PassageAbility.FindText)

        for (term in listOf("notice period is", "notice  period", "notice\nperiod")) {
            assertEquals(listOf("broken"), search.findText(listOf(term), acme, limit = 10).passages.map { it.documentId }, "term: $term")
        }
    }

    /** Pages of a text search together hold each match once, in the order of one long page, and each knows the total. */
    @Test
    public fun `pages of a text search give every match once and in one order`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 5) + documentsOf(globex, 5)).with(PassageAbility.FindText)
        val found = mutableListOf<Passage>()
        var cursor: String? = null
        do {
            val page = search.findText(listOf(TERM), acme, limit = 2, cursor)
            assertTrue(page.passages.size <= 2, "a page has at most limit passages, this one ${page.passages.size}")
            assertTotal(5, page)
            found += page.passages
            cursor = page.nextCursor
            assertTrue(found.size <= 5, "the pages hold ${found.size} passages, and 5 match")
        } while (cursor != null)

        assertFound(acme, 5, PassagePage(found))
        assertEquals(search.findText(listOf(TERM), acme, limit = 10).passages, found)
    }

    /** A cursor is bound to the terms, the documents and the scope. */
    @Test
    public fun `a cursor of another text search is refused`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3) + documentsOf(globex, 3)).with(PassageAbility.FindText)
        fun next(page: PassageMatches) = page.nextCursor ?: fail("a page of 1 out of 3 matches has no next cursor")
        val cursor = next(search.findText(listOf(TERM), acme, limit = 1))
        val foreign = next(search.findText(listOf(TERM), globex, limit = 1))

        assertRefused { search.findText(listOf("thirty days"), acme, limit = 1, cursor) }
        assertRefused { search.findText(listOf(TERM, "thirty days"), acme, limit = 1, cursor) }
        assertRefused { search.findText(listOf(TERM), acme, limit = 1, cursor, setOf("acme-2")) }
        assertRefused { search.findText(listOf(TERM), acme, limit = 1, foreign) }
        assertRefused { search.findText(listOf(TERM), acme, limit = 1, nextCursor(search.search(TERM, acme, limit = 1))) }
        assertRefused { search.findText(listOf(TERM), acme, limit = 1, "1") }
        assertRefused { search.findText(listOf(TERM), acme, limit = 1, "") }
    }

    /** The limit and the total count what matches, and a document id is not a permission. */
    @Test
    public fun `a text search keeps to the documents it names and to the scope`(): Unit = runBlocking {
        val search = searchOver(
            List(20) { document("before-$it", globex) } +
                List(20) { StoredDocument("without-$it", "The rent is due.", acme, "page 1") } +
                List(4) { document("acme-$it", acme) } +
                List(20) { document("after-$it", globex) },
        ).with(PassageAbility.FindText)

        val found = search.findText(listOf(TERM), acme, limit = 4)
        val named = search.findText(listOf(TERM), acme, limit = 4, documentIds = setOf("acme-1", "acme-3", "without-1", "before-1"))

        assertEquals(List(4) { "acme-$it" }, found.passages.map { it.documentId }.sorted())
        assertTotal(4, found)
        assertEquals(listOf("acme-1", "acme-3"), named.passages.map { it.documentId }.sorted())
        assertTotal(2, named)
        val nothing = PassageMatches(emptyList(), total = 0)
        assertEquals(nothing, search.findText(listOf(TERM), acme, limit = 4, documentIds = setOf("before-1")), "another tenant's document")
        assertEquals(nothing, search.findText(listOf("no such words"), acme, limit = 4), "nothing found is an empty page")
    }

    /** Another tenant's documents are not in the list, and each entry says under which scope it was stored. */
    @Test
    public fun `the list has the documents of the scope`(): Unit = runBlocking {
        val acmeNorth = SearchScope("tenant" to "acme", "project" to "north")
        val search = searchOver(documentsOf(acme, 2) + document("north", acmeNorth) + documentsOf(globex, 3)).with(PassageAbility.ListDocuments)

        val listed = search.listDocuments(acme, limit = 10)

        assertEquals(listOf("acme-0" to acme, "acme-1" to acme, "north" to acmeNorth), listed.documents.map { it.id to it.scope }.sortedBy { it.first })
        assertTrue(listed.documents.all { it.passageCount == 1 }, "each document is one passage: $listed")
        assertNull(listed.nextCursor, "every document is on this page")
        assertEquals(listOf("north"), search.listDocuments(acmeNorth, limit = 10).documents.map { it.id })
        assertEquals(DocumentPage(emptyList()), search.listDocuments(SearchScope("tenant" to "initech"), limit = 10))
    }

    /** Pages of the list together hold each document once, in the order of one long page. */
    @Test
    public fun `pages of the list give every document once and in one order`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 5) + documentsOf(globex, 5)).with(PassageAbility.ListDocuments)
        val listed = mutableListOf<IndexedDocument>()
        var cursor: String? = null
        do {
            val page = search.listDocuments(acme, limit = 2, cursor)
            assertTrue(page.documents.size <= 2, "a page has at most limit documents, this one ${page.documents.size}")
            listed += page.documents
            cursor = page.nextCursor
            assertTrue(listed.size <= 5, "the pages hold ${listed.size} documents, and there are 5")
        } while (cursor != null)

        assertEquals(List(5) { "acme-$it" }, listed.map { it.id }.sorted())
        assertEquals(search.listDocuments(acme, limit = 10).documents, listed)
    }

    /** A cursor of the list is bound to its scope, and one that the index did not make is refused. */
    @Test
    public fun `a cursor of another list of documents is refused`(): Unit = runBlocking {
        val search = searchOver(documentsOf(acme, 3) + documentsOf(globex, 3)).with(PassageAbility.ListDocuments)
        val foreign = search.listDocuments(globex, limit = 1).nextCursor ?: fail("a page of 1 out of 3 documents has no next cursor")

        assertRefused { search.listDocuments(acme, limit = 1, foreign) }
        assertRefused { search.listDocuments(acme, limit = 1, nextCursor(search.search(QUERY, acme, limit = 1))) }
        assertRefused { search.listDocuments(acme, limit = 1, "1") }
        assertRefused { search.listDocuments(acme, limit = 1, "") }
    }

    private fun PassageSearch.with(ability: PassageAbility): PassageSearch =
        if (ability in abilities) this else abort("This index has no $ability in its abilities. It is optional: searchTools then offers no tool for it.")

    private suspend fun PassageSearch.at(
        locator: String,
        scope: SearchScope,
        limit: Int = 10,
        documentIds: Set<String>? = null,
    ): List<Passage> = try {
        fetchAt(locator, scope, limit, documentIds)
    } catch (e: UnsupportedOperationException) {
        if (PassageAbility.FetchAt in abilities) throw e
        abort("This index has no fetchAt. It is optional: withPagesWithoutText then looks for its report by a search.")
    }

    private fun documentsOf(scope: SearchScope, count: Int) =
        List(count) { document("${scope.pairs.getValue("tenant")}-$it", scope) }

    private fun document(id: String, scope: SearchScope, locator: String = "page 1") =
        StoredDocument(id, "The notice period is thirty days.", scope, locator)

    private fun assertFound(scope: SearchScope, count: Int, page: PassagePage) {
        val tenant = scope.pairs.getValue("tenant")
        assertEquals(List(count) { "$tenant-$it" }, page.passages.map { it.documentId }.sorted())
        assertTrue(page.passages.all { scope.admits(it.scope) }, "each passage says the scope it was stored under")
    }

    private fun assertTotal(count: Int, page: PassageMatches) {
        val right = if (page.totalIsAtLeast) page.total <= count else page.total == count
        assertTrue(right, "$count passages match, and the page says ${if (page.totalIsAtLeast) "at least " else ""}${page.total}")
    }

    private fun nextCursor(page: PassagePage): String =
        page.nextCursor ?: fail("a page of 1 out of 3 matches has no next cursor")

    private suspend fun assertRefused(call: suspend () -> Any) {
        val page = try {
            call()
        } catch (_: CursorRefusedException) {
            return
        }
        fail<Unit>("the cursor was accepted and returned $page; throw CursorRefusedException")
    }

    private companion object {
        const val QUERY = "notice period"
        const val TERM = "notice period"
        const val STORE_THE_LOCATOR = "searchOver stores StoredDocument.locator as the locator of the passage"
        val acme = SearchScope("tenant" to "acme")
        val globex = SearchScope("tenant" to "globex")
    }
}

/** Experimental: a document that [PassageSearchContract] asks an index to hold, short enough for one passage. */
@ExperimentalKaitApi
public class StoredDocument internal constructor(
    /** Id of the document, which its passage has too. */
    public val documentId: String,
    /** The text of its one passage. */
    public val text: String,
    /** The scope it is stored under. */
    public val scope: SearchScope,
    /** The locator of its passage. Only the cases of a read by locator need it. */
    public val locator: String,
)
