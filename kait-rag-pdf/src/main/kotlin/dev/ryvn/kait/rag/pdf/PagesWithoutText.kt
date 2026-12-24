@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPage
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.Passage
import dev.ryvn.kait.rag.PassageAbility
import dev.ryvn.kait.rag.PassageMatches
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
 * there is none. It is a note, not [Passage.citable]: `sources` leaves it out, and a citation of it has no source.
 *
 * It has the [PassageSearch.abilities] of the index. A [PassageSearch.findText] ends its first page with the report in
 * the same way, of the documents it was asked for, and does not count it as a match. The part behind the report is in the
 * index like any other: a text search for its own words finds and counts it, and [PassageSearch.listDocuments] counts
 * it among the passages of its document.
 *
 * It keeps nothing itself: for each first page it reads the last part of [PdfDocument.parts] by its locator, with
 * [PassageSearch.fetchAt] in the same scope, so no text of a document can hide it. It names up to 50 documents and says
 * when there may be more; then it reads once again, for the documents on this page, and names those first.
 *
 * It works over any index that holds those parts. One without [PassageSearch.fetchAt] is searched for the words of the
 * part instead. Pages that copy all of them are passed over; behind a thousand of them it stops, and says that pages
 * may be missing from the report. Pages with some of the words can hide it there. A part that the index returns from
 * outside the scope or from another place fails the search with [IllegalStateException].
 */
@ExperimentalKaitApi
public fun PassageSearch.withPagesWithoutText(): PassageSearch = PagesWithoutTextSearch(this)

private class PagesWithoutTextSearch(private val index: PassageSearch) : PassageSearch {
    override val abilities: Set<PassageAbility> get() = index.abilities

    override suspend fun search(query: String, scope: SearchScope, limit: Int, cursor: String?): PassagePage {
        val notices = (if (cursor == null) notices(scope) else null) ?: return find(query, scope, limit, cursor)
        val found = find(query, scope, maxOf(1, limit - 1))
        return found.withPassages(found.passages.withReport(notices, scope, limit))
    }

    override suspend fun findText(
        terms: List<String>,
        scope: SearchScope,
        limit: Int,
        cursor: String?,
        documentIds: Set<String>?,
    ): PassageMatches {
        val notices = if (cursor == null) notices(scope, documentIds) else null
        val found = index.findText(terms, scope, if (notices == null) limit else maxOf(1, limit - 1), cursor, documentIds)
        val passages = found.passages.map { it.marked() }
        return found.withPassages(if (notices == null) passages else passages.withReport(notices, scope, limit))
    }

    override suspend fun listDocuments(scope: SearchScope, limit: Int, cursor: String?): DocumentPage =
        index.listDocuments(scope, limit, cursor)

    override suspend fun fetch(id: String, scope: SearchScope): Passage? =
        if (id == REPORT_ID) notices(scope)?.let { report(it.passages, it.more, scope) } else index.fetch(id, scope)?.marked()

    override suspend fun fetchAt(locator: String, scope: SearchScope, limit: Int, documentIds: Set<String>?): List<Passage> =
        index.fetchAt(locator, scope, limit, documentIds).map { it.marked() }

    private suspend fun find(query: String, scope: SearchScope, limit: Int, cursor: String? = null): PassagePage =
        index.search(query, scope, limit, cursor).let { page -> page.withPassages(page.passages.map { it.marked() }) }

    /** These matches with the report after them, when [limit] has a place for it. */
    private suspend fun List<Passage>.withReport(notices: Notices, scope: SearchScope, limit: Int): List<Passage> {
        if (size >= limit) return this
        val ofFound = if (notices.more && isNotEmpty()) read(scope, map { it.documentId }.toSet()).orEmpty() else emptyList()
        return this + report(ofFound + notices.passages, notices.more, scope)
    }

    /** The part behind the report can match a query itself, and is a note then too. */
    private fun Passage.marked(): Passage = if (locator == NOTICE_LOCATOR) withCitable(false) else this

    /** The parts that name pages without text, of [documentIds] or of every document; null when there are none. */
    private suspend fun notices(scope: SearchScope, documentIds: Set<String>? = null): Notices? {
        val all = read(scope, documentIds) ?: return search(scope, documentIds)
        return if (all.isEmpty()) null else Notices(all.take(MAX_NOTICES), more = all.size > MAX_NOTICES)
    }

    /** Those parts, of [documentIds] or of every document, and one more than are named; null when this index cannot look. */
    private suspend fun read(scope: SearchScope, documentIds: Set<String>? = null): List<Passage>? {
        val read = try {
            index.fetchAt(NOTICE_LOCATOR, scope, MAX_NOTICES + 1, documentIds)
        } catch (_: UnsupportedOperationException) {
            return null
        }
        read.forEach {
            check(it.locator == NOTICE_LOCATOR && (documentIds == null || it.documentId in documentIds)) {
                "PassageSearch.fetchAt was asked for '$NOTICE_LOCATOR' and returned passage '${it.id}' at '${it.locator}' of " +
                    "another place or document, so the search was stopped. Compare the stored locator and document id " +
                    "whole; PassageSearchContract checks it."
            }
        }
        return read.inScope(scope)
    }

    /** The same by the words of the part, for an index that cannot look at a place. */
    private suspend fun search(scope: SearchScope, documentIds: Set<String>?): Notices? {
        val notices = mutableListOf<Passage>()
        var cursor: String? = null
        var searches = 0
        do {
            val found = index.search(NOTICE, scope, MAX_NOTICES, cursor)
            val (new, pages) = found.passages.partition { it.locator == NOTICE_LOCATOR }
            notices += new.filter { documentIds == null || it.documentId in documentIds }
            cursor = found.nextCursor?.takeIf { found.passages.last().locator == NOTICE_LOCATOR || pages.any { it.copiesNotice() } }
        } while (cursor != null && notices.size <= MAX_NOTICES && ++searches < MAX_SEARCHES)
        val more = cursor != null || notices.size > MAX_NOTICES
        return if (notices.isEmpty() && !more) null else Notices(notices.inScope(scope).take(MAX_NOTICES), more)
    }

    private fun List<Passage>.inScope(scope: SearchScope): List<Passage> = onEach { notice ->
        check(scope.admits(notice.scope)) {
            "PassageSearch returned passage '${notice.id}', which is stored outside the scope of the call, so the search " +
                "was stopped. Join the scope with AND to every query of the index; PassageSearchContract checks it."
        }
    }

    private fun report(notices: List<Passage>, more: Boolean, scope: SearchScope): Passage {
        val hidden = if (notices.isEmpty()) "some pages, and could not find out which" else "the pages below"
        val named = notices.distinctBy { it.id }.take(MAX_NOTICES)
        return Passage(
            id = REPORT_ID,
            documentId = REPORT_ID,
            locator = NOTICE_LOCATOR,
            text = "This is not a match. The search cannot see $hidden; say so when the answer may be on one of them." +
                named.joinToString("") { "\n${it.documentId}: ${it.text}" } +
                if (more) "\nDocuments may have such pages that are not named here." else "",
            scope = scope,
        ).withCitable(false)
    }

    /** [more] is true when documents may have such pages that [passages] does not name. */
    private class Notices(passages: List<Passage>, val more: Boolean) {
        val passages: List<Passage> = passages.sortedBy { it.documentId }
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
