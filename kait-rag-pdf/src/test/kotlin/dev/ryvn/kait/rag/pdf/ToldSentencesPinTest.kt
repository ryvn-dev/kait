@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.InMemoryDocumentIndex
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalKaitApi::class)
class ToldSentencesPinTest {
    @TempDir
    lateinit var dir: Path

    private val acme = SearchScope("tenant" to "acme")

    @Test
    fun `the report names each document and its pages without text`() = runTest {
        val index = InMemoryDocumentIndex()
        val lease = readPdf("lease", dir.resolve("lease.pdf").pdf("The rent is 900.", SCAN, "Pets are welcome."))
        index.put(lease.documentId, lease.parts, acme)
        val annex = readPdf("annex", dir.resolve("annex.pdf").pdf(SCAN, "The garage is included."))
        index.put(annex.documentId, annex.parts, acme)

        val report = index.withPagesWithoutText().search("deposit", acme, 5).passages.single()

        assertFalse(report.citable)
        assertEquals(
            "This is not a match. The search cannot see the pages below; say so when the answer may be on one " +
                "of them.\n" +
                "annex: No text could be read on some pages: scans, drawings or empty pages. What they show is " +
                "not known. Pages: 1.\n" +
                "lease: No text could be read on some pages: scans, drawings or empty pages. What they show is " +
                "not known. Pages: 2.",
            report.text,
        )
    }

    @Test
    fun `the report says when it could not find which pages have no text`() = runTest {
        val copy = Passage(
            id = "trap-1",
            documentId = "trap",
            locator = "page 1",
            text = "No text could be read on some pages: scans, drawings or empty pages. " +
                "What they show is not known.",
            scope = acme,
        )
        val crowded = object : PassageSearch {
            override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage =
                PassagePage(listOf(copy), nextCursor = "next")

            override suspend fun fetch(id: String, scope: SearchScope): Passage? = null
        }

        val page = crowded.withPagesWithoutText().search("deposit", acme, 5)

        assertEquals(listOf("trap", "pages-without-text"), page.passages.map { it.documentId })
        assertEquals(
            "This is not a match. The search cannot see some pages, and could not find out which; say so when " +
                "the answer may be on one of them.\n" +
                "Documents may have such pages that are not named here.",
            page.passages.last().text,
        )
    }
}
