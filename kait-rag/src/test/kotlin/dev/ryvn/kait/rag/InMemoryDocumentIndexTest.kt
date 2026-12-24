@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.test.PassageSearchContract
import dev.ryvn.kait.rag.test.StoredDocument
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryDocumentIndexContractTest : PassageSearchContract() {
    override suspend fun searchOver(documents: List<StoredDocument>): PassageSearch =
        InMemoryDocumentIndex().apply {
            documents.forEach { put(it.documentId, listOf(DocumentPart(it.text, it.locator)), it.scope) }
        }
}

class InMemoryDocumentIndexTest {
    private val acme = SearchScope("tenant" to "acme")
    private val globex = SearchScope("tenant" to "globex")
    private val index = InMemoryDocumentIndex(chunkChars = 60, overlapChars = 0)

    @Test
    fun `the passage with the rarer word comes first`() = runTest {
        index.put("a", "The lease covers the office and the garage.", acme)
        index.put("b", "The lease covers the office.", acme)
        index.put("c", "The deposit is two months of rent.", acme)

        assertEquals(listOf("a", "b"), index.search("office garage", acme, 10).passages.map { it.documentId })
    }

    @Test
    fun `other tenants' documents do not change the order`() = runTest {
        index.put("a", "alpha alpha beta", acme)
        index.put("b", "alpha beta beta", acme)
        val before = index.search("alpha beta", acme, 10).passages.map { it.id }
        repeat(20) { index.put("g$it", "beta gamma $it", globex) }

        assertEquals(before, index.search("alpha beta", acme, 10).passages.map { it.id })
    }

    @Test
    fun `put replaces the old passages and keeps the ids of unchanged ones`() = runTest {
        val pages = listOf(DocumentPart("The rent is 900.", "page 1"), DocumentPart("Pets are welcome.", "page 2"))
        val old = index.put("lease", pages, acme)

        val new = index.put("lease", listOf(pages[0], DocumentPart("Pets are not allowed.", "page 2")), acme)

        assertEquals(old[0], new[0])
        assertNotEquals(old[1].id, new[1].id)
        assertNull(index.fetch(old[1].id, acme), "an old id does not resolve to a new text")
        assertEquals(emptyList(), index.search("welcome", acme, 10).passages)
        assertEquals(new, index.put("lease", listOf(pages[0], DocumentPart("Pets are not allowed.", "page 2")), acme))
    }

    @Test
    fun `the same document id in two scopes is two documents with ids of their own`() = runTest {
        val ours = index.put("lease", "The rent is 900.", acme).single()
        val theirs = index.put("lease", "The rent is 900.", globex).single()

        assertNotEquals(ours.id, theirs.id)
        assertTrue(index.remove("lease", acme))
        assertEquals(theirs, index.fetch(theirs.id, globex))
    }

    @Test
    fun `a removed document is gone and its id is retired for good`() = runTest {
        val passage = index.put("lease", "The rent is 900.", acme).single()

        assertTrue(index.remove("lease", acme))
        assertFalse(index.remove("lease", acme))

        assertNull(index.fetch(passage.id, acme))
        assertEquals(PassagePage(emptyList()), index.search("rent", acme, 10))
        val refused = assertFailsWith<IllegalStateException> { index.put("lease", "The rent is 900.", acme) }
        assertContains(refused.message!!, "Use a new id")
        index.put("lease-v2", "The rent is 950.", acme)
    }

    @Test
    fun `removeAll deletes what the scope admits and an empty scope cannot be made`() = runTest {
        index.put("a", "The rent is 900.", SearchScope("tenant" to "acme", "project" to "north"))
        index.put("b", "The rent is 900.", acme)
        val kept = index.put("c", "The rent is 900.", globex)

        assertFailsWith<IllegalArgumentException> { index.removeAll(SearchScope(emptyMap())) }
        assertEquals(2, index.removeAll(acme))

        assertEquals(emptyList(), index.search("rent", acme, 10).passages)
        assertEquals(kept, index.search("rent", globex, 10).passages)
    }

    @Test
    fun `a document without text is refused and the old one stays`() = runTest {
        val old = index.put("scan", "The rent is 900.", acme)

        val refused = assertFailsWith<IllegalArgumentException> { index.put("scan", listOf(DocumentPart("  \n", "page 1")), acme) }

        assertContains(refused.message!!, "text recognition")
        assertEquals(old, index.search("rent", acme, 10).passages)
    }

    @Test
    fun `a read by locator returns every piece of that place in every document`() = runTest {
        val long = index.put("lease", listOf(DocumentPart("The rent is 900. ".repeat(10), "page 1"), DocumentPart("Pets.", "page 2")), acme)
        val short = index.put("annex", listOf(DocumentPart("The keys.", "page 1")), acme)
        val pageOne = long.dropLast(1) + short

        assertTrue(pageOne.size > 2)
        assertEquals(pageOne.toSet(), index.fetchAt("page 1", acme, 50).toSet())
        assertEquals(short, index.fetchAt("page 1", acme, 50, setOf("annex")))
        assertFailsWith<IllegalArgumentException> { index.fetchAt("page 1", acme, 0) }
    }

    @Test
    fun `a text search gives the pages of a document in their order, one document after the other`() = runTest {
        val pages = List(12) { DocumentPart(if (it % 2 == 0) "The rent of month $it." else "Nothing here.", "page ${it + 1}") }
        val lease = index.put("lease", pages, acme)
        val annex = index.put("annex", "The rent again.", acme)
        val matching = lease.filterIndexed { i, _ -> i % 2 == 0 } + annex
        assertEquals(matching, index.findText(listOf("rent"), acme, 50).passages)

        val first = index.findText(listOf("rent"), acme, 5)
        val second = index.findText(listOf("rent"), acme, 5, first.nextCursor)

        assertEquals(matching, first.passages + second.passages)
        assertEquals(listOf(7, 7), listOf(first.total, second.total))
        assertFailsWith<IllegalArgumentException> { index.findText(emptyList(), acme, 5) }
        assertFailsWith<IllegalArgumentException> { index.findText(listOf(" "), acme, 5) }
        assertFailsWith<IllegalArgumentException> { index.findText(List(11) { "t$it" }, acme, 5) }
        assertFailsWith<IllegalArgumentException> { index.findText(listOf("rent"), acme, 0) }
        index.remove("lease", acme)
        assertContains(assertFailsWith<CursorRefusedException> { index.findText(listOf("rent"), acme, 5, first.nextCursor) }.message!!, "changed")
    }

    @Test
    fun `a text search sees one letter in every way a file can write it`() = runTest {
        index.put("ligature", "The o\uFB03ce is closed.", acme)
        index.put("two-marks", "The cafe\u0301 is open.", acme)
        index.put("wide", "Room \uFF11\uFF12.", acme)
        index.put("german", "Die STRASSE ist lang.", acme)

        val wanted = mapOf("office" to "ligature", "CAF\u00C9" to "two-marks", "room 12" to "wide", "stra\u00DFe" to "german")
        for ((term, id) in wanted) {
            assertEquals(listOf(id), index.findText(listOf(term), acme, 5).passages.map { it.documentId }, term)
        }
    }

    @Test
    fun `the list has a document once for each scope it is stored under`() = runTest {
        index.put("lease", listOf(DocumentPart("One.", "page 1"), DocumentPart("Two.", "page 2")), acme)
        val north = SearchScope("tenant" to "acme", "project" to "north")
        index.put("lease", "Three.", north)

        val listed = index.listDocuments(acme, 10).documents

        assertEquals(
            listOf(
                IndexedDocument("lease", 2, acme).withFirstLocator("page 1"),
                IndexedDocument("lease", 1, north).withFirstLocator("characters 1-6"),
            ),
            listed,
        )
        assertEquals(PassageAbility.entries.toSet(), index.abilities)
    }

    @Test
    fun `text in scripts without spaces is found by part of a sentence`() = runTest {
        index.put("zh", "租約的押金是兩個月租金。", acme)
        index.put("th", "ค่าเช่าเดือนละเก้าพันบาท", acme)

        assertEquals("zh", index.search("押金", acme, 1).passages.single().documentId)
        assertEquals("th", index.search("ค่าเช่า", acme, 1).passages.single().documentId)
    }

    @Test
    fun `a query without a word finds nothing`() = runTest {
        index.put("a", "The rent is 900.", acme)

        assertEquals(PassagePage(emptyList()), index.search("?!", acme, 10))
    }
}

class SearchScopeTest {
    @Test
    fun `a scope that would admit everything or nobody in particular cannot be made`() {
        assertContains(assertFailsWith<IllegalArgumentException> { SearchScope(emptyMap()) }.message!!, "every document")
        assertFailsWith<IllegalArgumentException> { SearchScope("tenant" to " ") }
        assertFailsWith<IllegalArgumentException> { SearchScope("" to "acme") }
    }

    @Test
    fun `two values for one key are refused, not silently reduced to the last`() {
        assertFailsWith<IllegalArgumentException> { SearchScope("tenant" to "acme", "tenant" to "globex") }
        assertEquals(SearchScope("tenant" to "acme"), SearchScope("tenant" to "acme", "tenant" to "acme"))
    }

    @Test
    fun `a scope does not change with the map it was made from`() {
        val pairs = mutableMapOf("tenant" to "acme")
        val scope = SearchScope(pairs)
        pairs.clear()

        assertEquals(SearchScope("tenant" to "acme"), scope)
    }

    @Test
    fun `an empty page with a cursor cannot be made`() {
        assertFailsWith<IllegalArgumentException> { PassagePage(emptyList(), nextCursor = "next") }
    }
}

class ChunkingTest {
    private val scope = SearchScope("tenant" to "acme")

    @Test
    fun `passages stay in their page, within the size, and together hold the whole text`() {
        val sentence = "Sentence number %d says one thing. "
        val pages = List(3) { page -> DocumentPart((1..12).joinToString("") { sentence.format(page * 100 + it) }, "page ${page + 1}") }

        val passages = chunkPassages("contract", pages, scope, maxChars = 120, overlapChars = 40)

        assertTrue(passages.all { it.text.length <= 120 })
        assertEquals(passages.size, passages.map { it.id }.distinct().size)
        pages.forEach { page ->
            val texts = passages.filter { it.locator == page.locator }.map { it.text }
            assertTrue(texts.size > 1)
            Regex("Sentence number \\d+ says one thing\\.").findAll(page.text).forEach { found ->
                assertTrue(texts.any { found.value in it }, found.value)
            }
        }
    }

    @Test
    fun `a text without locators is located by its characters`() {
        val text = "  First paragraph here.\n\nSecond paragraph there."

        val passages = chunkPassages("note", listOf(DocumentPart(text)), scope, maxChars = 30, overlapChars = 0)

        assertEquals(listOf("First paragraph here.", "Second paragraph there."), passages.map { it.text })
        assertEquals(listOf("characters 3-23", "characters 26-48"), passages.map { it.locator })
    }

    @Test
    fun `a text without spaces is cut hard but never inside a character`() {
        val text = "\uD83D\uDE00".repeat(100)

        val passages = chunkPassages("emoji", listOf(DocumentPart(text)), scope, maxChars = 21, overlapChars = 5)

        assertTrue(passages.all { it.text.length <= 21 && it.text.length % 2 == 0 && it.text.first().isHighSurrogate() })
        assertTrue(passages.last().locator.endsWith("-200"))
    }

    @Test
    fun `the same document gives the same ids`() {
        val parts = listOf(DocumentPart("The rent is 900.", "page 1"), DocumentPart("Pets are welcome.", "page 2"))

        assertEquals(chunkPassages("lease", parts, scope), chunkPassages("lease", parts, scope))
    }

    @Test
    fun `parts without a place and sizes that do not fit are refused`() {
        val parts = listOf(DocumentPart("one", "page 1"), DocumentPart("two"))

        assertContains(assertFailsWith<IllegalArgumentException> { chunkPassages("a", parts, scope) }.message!!, "page 4")
        assertFailsWith<IllegalArgumentException> { InMemoryDocumentIndex(chunkChars = 200) }
        assertFailsWith<IllegalArgumentException> { InMemoryDocumentIndex(chunkChars = 5, overlapChars = 0) }
    }
}
