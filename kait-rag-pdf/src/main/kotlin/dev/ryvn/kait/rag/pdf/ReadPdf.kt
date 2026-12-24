@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.rag.DocumentPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: the text of a PDF by page, from [readPdf]. Index it under a scope that the application chooses:
 *
 * ```
 * val pdf = readPdf("lease.pdf", file)
 * index.put(pdf.documentId, pdf.parts, SearchScope("tenant" to user.tenant))
 * ```
 */
@ExperimentalKaitApi
public class PdfDocument internal constructor(
    /** The id given to [readPdf]. */
    public val documentId: String,
    /** How many pages the file has, with and without text. */
    public val pageCount: Int,
    /**
     * One part for each page with text, located as `page 12`, and last, when [pagesWithoutText] is not empty, one part
     * that names those pages. Index all of them: `withPagesWithoutText` finds that last part.
     */
    public val parts: List<DocumentPart>,
    /**
     * The pages without a letter or digit to extract, in order: scans, drawings or empty pages. This module has no text
     * recognition. A scan with a little real text, such as a stamped page number, counts as a page with text.
     */
    public val pagesWithoutText: List<Int>,
    /**
     * True when the file opens without a password and its author did not permit copying text out of it. The text was
     * read all the same; refuse the file here if your application must respect that.
     */
    public val extractionRestricted: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is PdfDocument &&
            documentId == other.documentId &&
            pageCount == other.pageCount &&
            parts == other.parts &&
            pagesWithoutText == other.pagesWithoutText &&
            extractionRestricted == other.extractionRestricted

    override fun hashCode(): Int = listOf(documentId, pageCount, parts, pagesWithoutText, extractionRestricted).hashCode()

    override fun toString(): String =
        "PdfDocument(documentId=$documentId, pageCount=$pageCount, pagesWithoutText=$pagesWithoutText, " +
            "extractionRestricted=$extractionRestricted)"
}

/**
 * Experimental: reads the text of the PDF in [file], page by page, for an index of `kait-rag`. The file may come from a
 * user you do not trust.
 *
 * **Pages** are counted from 1 in the order of the file, as the page box of a viewer counts them. The number printed on
 * a page, or the label the file gives it, can differ: labels can be missing or repeated, and the file's author writes
 * them. A sentence that runs over a page break is in two parts, half on each page.
 *
 * **Nothing in the file is run or followed**: no script, no action, no link, no embedded file. The title and the other
 * metadata are not read. [documentId], which names the document in every source, comes from you (1 to 200 characters,
 * no control characters).
 *
 * **All or nothing.** A file that cannot be read whole throws [KaitConfigurationException] and returns no pages:
 * - KAIT-E235: it is encrypted and does not open without a password.
 * - KAIT-E236: it cannot be opened, is damaged or not a PDF, or was written to while it was read. A broken
 *   cross-reference table is not repaired, since pages can get lost.
 * - KAIT-E237: it is over one of the limits below; the message names which.
 * - KAIT-E238: no page has text, as in a scan.
 *
 * **Limits.** At most [maxFileBytes] bytes, [maxPages] pages, [maxPageChars] characters on one page and [maxChars] in
 * all. Compressed data that has to be unpacked may grow to [maxDecodedBytes] in all and a quarter of that in one
 * stream; images are not unpacked. A font with a table for more than 65,536 characters is refused too. The call returns
 * within about [timeout]: a parser that does not stop then is left behind on its own daemon thread, and while four of
 * them are, a new call is refused with KAIT-E237. These limits do not bound memory: a small hostile file can fill the
 * heap, so read files of people you do not trust in a process of its own.
 *
 * A [documentId] or a limit that cannot work is refused with KAIT-E216 before the file is opened. No message has the
 * path of the file; the cause of one can have it.
 */
@ExperimentalKaitApi
public suspend fun readPdf(
    documentId: String,
    file: Path,
    maxFileBytes: Long = 50_000_000,
    maxPages: Int = 2_000,
    maxPageChars: Int = 100_000,
    maxChars: Int = 10_000_000,
    maxDecodedBytes: Long = 256_000_000,
    timeout: Duration = 60.seconds,
): PdfDocument {
    requireSetting(documentId.isNotBlank() && documentId.length <= MAX_DOCUMENT_ID_CHARS && documentId.none { it.isISOControl() }) {
        "A documentId must be 1 to $MAX_DOCUMENT_ID_CHARS characters, not blank and without control characters; " +
            "this one has ${documentId.length} characters."
    }
    requireSetting(maxFileBytes > 0 && maxPages > 0 && maxPageChars > 0 && maxChars > 0 && maxDecodedBytes >= 4) {
        "A limit of readPdf is too small to read any file. Leave it out for the default, or raise it."
    }
    requireSetting(timeout >= 1.milliseconds && timeout.isFinite()) {
        "The timeout of readPdf is $timeout; use a finite time of 1 millisecond or more."
    }
    val limits = Limits(maxFileBytes, maxPages, maxPageChars, maxChars, maxDecodedBytes, timeout)
    if (running.count { it.isOverdue(STOP_GRACE) } >= MAX_LEFT_BEHIND) {
        throw overLimit(
            documentId,
            "was not opened, because $MAX_LEFT_BEHIND earlier reads that were given up have not stopped yet",
            "Try again in a while; if that does not help, restart the process.",
        )
    }
    val guard = Guard(limits)
    val outcome = CompletableDeferred<Result<PdfDocument>>()
    thread(isDaemon = true, name = "kait-rag-pdf") {
        running += guard
        try {
            outcome.complete(runCatching { extract(documentId, file, limits, guard) })
        } finally {
            running -= guard
        }
    }
    // A dispatcher of its own, so that a test's virtual time does not end the wait early.
    val ended = withContext(Dispatchers.Default) {
        try {
            withTimeoutOrNull(timeout + STOP_GRACE) { outcome.await() }
        } finally {
            guard.abandon()
        }
    }
    return (ended ?: throw overLimit(documentId, guard.outOfTime())).getOrThrow()
}

private inline fun requireSetting(valid: Boolean, problem: () -> String) {
    if (!valid) throw KaitConfigurationException("KAIT-E216", "${problem()} Nothing was read.")
}

private const val MAX_DOCUMENT_ID_CHARS = 200

/** The reads of this process whose thread has not ended. */
private val running: MutableSet<Guard> = ConcurrentHashMap.newKeySet()

/**
 * Each parser left behind can keep a processor busy and its file in memory until it is done, so more than a few would
 * take down the service that leaving them behind is meant to keep up.
 */
private const val MAX_LEFT_BEHIND = 4

/** How long a parser that notices the deadline by itself has to close the file before the caller goes on. */
private val STOP_GRACE = 500.milliseconds
