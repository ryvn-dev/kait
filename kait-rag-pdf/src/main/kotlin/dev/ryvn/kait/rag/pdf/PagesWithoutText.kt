@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassagePage
import dev.ryvn.kait.rag.PassageSearch
import dev.ryvn.kait.rag.SearchScope

/**
 * Experimental: this index, with a report of the pages it could not look at. Give it to `searchTools` in place of the
 * index itself:
 *
 * ```
 * tools { searchTools(index.withPagesWithoutText(), about = "the user's contracts") { user -> SearchScope("tenant" to user.tenant) } }
 * ```
 *
 * When the caller's scope holds documents of [readPdf] with pages without text, the first page of every search ends
 * with one more passage that names those documents and pages. So a scanned page is never "nothing found". The report
 * takes one of the places on the page; when there is only one place, a match goes first and the report comes only when
 * there is none. It has an id and a locator of its own, so it is no source for a claim about `page 3`.
 *
 * It keeps nothing itself: it finds the last part of [PdfDocument.parts] by a second search of this index in the same
 * scope, so it works over any index that holds those parts, and as well as that index finds a sentence by its own
 * words. Pages that copy those words are passed over; behind a thousand of them it stops, and says that pages may be
 * missing from the report. It names up to 50 documents and says when there may be more. A part that the index returns
 * from outside the scope fails the search with [IllegalStateException].
 */
@ExperimentalKaitApi
public fun PassageSearch.withPagesWithoutText(): PassageSearch = PagesWithoutTextSearch(this)

private class PagesWithoutTextSearch(private val index: PassageSearch) : PassageSearch {
    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        val report = if (cursor == null) report(scope) else null
        if (report == null) return index.search(query, scope, limit, cursor)
        val found = index.search(query, scope, maxOf(1, limit - 1))
        return if (found.passages.size < limit) PassagePage(found.passages + report, found.nextCursor) else found
    }

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        if (id == REPORT_ID) report(scope) else index.fetch(id, scope)

    private suspend fun report(scope: SearchScope): Passage? {
        val notices = mutableListOf<Passage>()
        var cursor: String? = null
        var searches = 0
        do {
            val found = index.search(NOTICE, scope, MAX_NOTICES, cursor)
            val (new, pages) = found.passages.partition { it.locator == NOTICE_LOCATOR }
            notices += new
            cursor = found.nextCursor?.takeIf { found.passages.last().locator == NOTICE_LOCATOR || pages.any { it.copiesNotice() } }
        } while (cursor != null && notices.size <= MAX_NOTICES && ++searches < MAX_SEARCHES)
        val more = cursor != null || notices.size > MAX_NOTICES
        if (notices.isEmpty() && !more) return null
        notices.forEach { notice ->
            check(scope.admits(notice.scope)) {
                "PassageSearch returned passage '${notice.id}', which is stored outside the scope of the call, so the search " +
                    "was stopped. Join the scope with AND to every query of the index; PassageSearchContract checks it."
            }
        }
        val hidden = if (notices.isEmpty()) "some pages, and could not find out which" else "the pages below"
        return Passage(
            id = REPORT_ID,
            documentId = REPORT_ID,
            locator = NOTICE_LOCATOR,
            text = "This is not a match. The search cannot see $hidden; say so when the answer may be on one of them." +
                notices.take(MAX_NOTICES).sortedBy { it.documentId }.joinToString("") { "\n${it.documentId}: ${it.text}" } +
                if (more) "\nDocuments may have such pages that are not named here." else "",
            scope = scope,
        )
    }
}

/** Whether a page has every word of the report, so that it can stand before the report in a search for it. */
private fun Passage.copiesNotice(): Boolean = noticeWords.all { text.contains(it, ignoreCase = true) }

/** The part that says in the index which [pages] have no text; null when there are none. */
internal fun noticeOf(pages: List<Int>): DocumentPart? =
    if (pages.isEmpty()) null else DocumentPart("$NOTICE Pages: ${ranges(pages)}.", NOTICE_LOCATOR)

private fun ranges(pages: List<Int>): String {
    val runs = mutableListOf<IntRange>()
    pages.forEach { page ->
        val last = runs.lastOrNull()
        if (last != null && last.last == page - 1) runs[runs.lastIndex] = last.first..page else runs += page..page
    }
    val named = runs.take(MAX_RANGES).joinToString { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
    val left = runs.drop(MAX_RANGES).sumOf { it.count() }
    return if (left == 0) named else "$named and $left more after them"
}

/** Told from every page of a document by its locator, which the file cannot choose. */
private const val NOTICE_LOCATOR = "pages without text"
private const val NOTICE = "No text could be read on some pages: scans, drawings or empty pages. What they show is not known."
private const val REPORT_ID = "pages-without-text"
private val noticeWords = NOTICE.split(Regex("\\W+")).filter { it.isNotEmpty() }
private const val MAX_NOTICES = 50
private const val MAX_SEARCHES = 20
private const val MAX_RANGES = 60
