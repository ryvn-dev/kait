@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.rag.DocumentPart
import org.apache.pdfbox.contentstream.operator.Operator
import org.apache.pdfbox.contentstream.operator.OperatorName
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.io.MemoryUsageSetting
import org.apache.pdfbox.io.RandomAccessReadBufferedFile
import org.apache.pdfbox.pdmodel.MissingResourceException
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.time.Duration

internal class Limits(
    val fileBytes: Long,
    val pages: Int,
    val pageChars: Int,
    val chars: Int,
    val decodedBytes: Long,
    val timeout: Duration,
)

/** The import went over a limit. Not an [IOException], which the parser would log and pass over in places. */
internal class ImportStopped(message: String, val remedy: String = RAISE_LIMIT) : RuntimeException(message)

/** Holds the limits that apply all through one import. Everything but [abandon] is called by the importing thread. */
internal class Guard(private val limits: Limits) {
    private val deadline = System.nanoTime() + limits.timeout.inWholeNanoseconds
    private var decoded = 0L

    /** When the import has to end: at its deadline, or before it once nobody waits for it any more. */
    @Volatile
    private var end = deadline

    /** The first limit that was passed, kept in case the parser swallowed the exception. */
    var stopped: ImportStopped? = null
        private set

    /** The first stream that could not be unpacked, which the parser may have passed over. */
    var broken: IOException? = null

    /** Bytes one stream may still unpack to. */
    val streamAllowance: Long get() = minOf(limits.decodedBytes / 4, limits.decodedBytes - decoded)

    fun checkTime() {
        if (System.nanoTime() - end >= 0) stop(outOfTime())
    }

    /** Whether the parser did not stop within [grace] of the end. */
    fun isOverdue(grace: Duration): Boolean = System.nanoTime() - end >= grace.inWholeNanoseconds

    fun outOfTime(): String = "was not read within ${limits.timeout} (timeout)"

    fun stop(problem: String): Nothing = throw stopped ?: ImportStopped(problem).also { stopped = it }

    /** Stops at a limit that is no parameter of [readPdf]. */
    fun stopForGood(problem: String): Nothing =
        throw stopped ?: ImportStopped(problem, "Open it in a viewer and print it to a new PDF.").also { stopped = it }

    fun unpacked(bytes: Long) {
        decoded += bytes
    }

    fun unpacksTooMuch(): Nothing =
        stop("has compressed data that unpacks to more than maxDecodedBytes = ${limits.decodedBytes} allows")

    fun abandon() {
        end = minOf(end - deadline, System.nanoTime() - deadline) + deadline
    }
}

private const val RAISE_LIMIT = "Ask for a smaller file or a part of it, or raise that limit of readPdf if you trust the file."

internal fun overLimit(documentId: String, problem: String, remedy: String = RAISE_LIMIT) =
    KaitConfigurationException("KAIT-E237", "The PDF '$documentId' $problem, so nothing of it was returned. $remedy")

private fun damaged(documentId: String, cause: Throwable) = KaitConfigurationException(
    "KAIT-E236",
    "The PDF '$documentId' is damaged or not a PDF, so nothing of it was returned. Upload it again; if it still " +
        "fails, open it in a viewer and save it as a new PDF. The cause says what the parser found.",
    cause,
)

private fun locked(documentId: String, cause: Throwable) = KaitConfigurationException(
    "KAIT-E235",
    "The PDF '$documentId' is encrypted and does not open without a password, so nothing of it was read. Ask for a " +
        "copy saved without a password.",
    cause,
)

private fun withoutText(documentId: String, pages: Int) = KaitConfigurationException(
    "KAIT-E238",
    "The PDF '$documentId' has no text on any of its $pages pages, so there is nothing to index; it is probably a " +
        "scan. Run text recognition (OCR) on it and read the result.",
)

internal fun extract(documentId: String, file: Path, limits: Limits, guard: Guard, beforePages: () -> Unit = {}): PdfDocument {
    val opened = opening(documentId) { attributes(file) }
    if (opened.size() > limits.fileBytes) {
        throw overLimit(documentId, "has ${opened.size()} bytes, more than maxFileBytes = ${limits.fileBytes}")
    }
    return opening(documentId) { RandomAccessReadBufferedFile(file.toFile()) }.use { source ->
        MemoryUsageSetting.setupMixed(SCRATCH_IN_MEMORY).streamCache.create().use { scratch ->
            val parser = BoundedParser(source, scratch, guard)
            try {
                val result = parser.parse(false).use {
                    beforePages()
                    read(documentId, it, limits, guard)
                }
                (guard.stopped ?: guard.broken)?.let { throw it }
                requireUnchanged(file, opened)
                result
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: Exception) {
                throw failure(documentId, e, parser, guard)
            } catch (e: StackOverflowError) {
                throw failure(documentId, e, parser, guard)
            }
        }
    }
}

private fun <T> opening(documentId: String, open: () -> T): T = try {
    open()
} catch (e: IOException) {
    throw KaitConfigurationException(
        "KAIT-E236",
        "The PDF '$documentId' could not be opened, so nothing of it was read. Give readPdf the path of a stored file " +
            "that this process may read. The cause says what the file system answered.",
        e,
    )
}

private fun attributes(file: Path) = Files.readAttributes(file, BasicFileAttributes::class.java)

/** The parser takes what is cut off for empty pages. Another file put in the place of this one does not touch what is open. */
private fun requireUnchanged(file: Path, opened: BasicFileAttributes) {
    val now = try {
        attributes(file)
    } catch (_: NoSuchFileException) {
        return
    }
    val sameFile = now.fileKey() == opened.fileKey()
    if (sameFile && (now.size() != opened.size() || now.lastModifiedTime() != opened.lastModifiedTime())) {
        throw IOException("The file changed while it was read.")
    }
}

private fun failure(documentId: String, e: Throwable, parser: BoundedParser, guard: Guard): KaitConfigurationException {
    val limit = guard.stopped
    return when {
        limit != null -> overLimit(documentId, limit.message.orEmpty(), limit.remedy)
        parser.locked -> locked(documentId, e)
        else -> damaged(documentId, e)
    }
}

private fun read(documentId: String, document: PDDocument, limits: Limits, guard: Guard): PdfDocument {
    val pageCount = countPages(document.documentCatalog.pages.cosObject, limits, guard)
    val stripper = PageTextStripper(limits, guard)
    stripper.writeText(document, stripper.writer)
    val (withText, empty) = (1..pageCount).partition { page -> stripper.pages[page].orEmpty().codePoints().anyMatch(Character::isLetterOrDigit) }
    (guard.stopped ?: guard.broken)?.let { throw it }
    if (withText.isEmpty()) throw withoutText(documentId, pageCount)
    return PdfDocument(
        documentId = documentId,
        pageCount = pageCount,
        parts = withText.map { DocumentPart(stripper.pages.getValue(it), "page $it") } + listOfNotNull(noticeOf(empty)),
        pagesWithoutText = empty,
        extractionRestricted = !document.currentAccessPermission.canExtractContent(),
    )
}

/**
 * Counts the pages in the tree itself, whose `Count` can lie, before the parser walks it. A page that is missing would
 * shift the number of every later one, and a branch used twice can multiply without end: both are damage.
 */
private fun countPages(root: COSDictionary, limits: Limits, guard: Guard): Int {
    val seen: MutableSet<COSDictionary> = Collections.newSetFromMap(IdentityHashMap())
    val open = ArrayDeque(listOf(root))
    var pages = 0
    while (open.isNotEmpty()) {
        guard.checkTime()
        val node = open.removeLast()
        if (node !== root && !node.containsKey(COSName.KIDS) && node.getCOSName(COSName.TYPE) != COSName.PAGES) {
            if (++pages > limits.pages) guard.stop("has more than maxPages = ${limits.pages} pages")
            requirePage(node)
            continue
        }
        if (!seen.add(node)) throw IOException("A branch of the page tree is used twice.")
        val kids = node.getCOSArray(COSName.KIDS) ?: throw IOException("A branch of the page tree has no pages.")
        for (i in 0 until kids.size()) {
            open += kids.getObject(i) as? COSDictionary ?: throw IOException("A page of the page tree is missing.")
        }
    }
    return pages
}

/** The parser passes over an entry that is not marked as a page, and every later page would get the number before its own. */
private fun requirePage(node: COSDictionary) {
    when (node.getCOSName(COSName.TYPE)) {
        COSName.PAGE -> Unit
        null -> node.setItem(COSName.TYPE, COSName.PAGE)
        else -> throw IOException("An entry of the page tree is something other than a page.")
    }
}

/** The parser's own text extraction, kept by page. A page without a content stream gets no entry. */
private class PageTextStripper(private val limits: Limits, private val guard: Guard) : PDFTextStripper() {
    val pages = HashMap<Int, String>()
    private val text = StringBuilder()
    private val fonts = FontTables(guard)
    private var charsBefore = 0
    private var glyphChars = 0

    val writer = object : Writer() {
        override fun write(chars: CharArray, offset: Int, length: Int) {
            if (charsBefore + text.length + length > limits.chars) guard.stop("has more than maxChars = ${limits.chars} characters")
            text.append(chars, offset, length)
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    init {
        lineSeparator = "\n"
        pageEnd = "\n"
    }

    override fun startPage(page: PDPage) {
        glyphChars = 0
        text.clear()
    }

    override fun endPage(page: PDPage) {
        pages[currentPageNo] = text.trim().toString()
        charsBefore += text.length
        text.clear()
    }

    // Some operators call another one with null operands.
    override fun processOperator(operator: Operator, operands: List<COSBase>?) {
        guard.checkTime()
        fontOf(operator, operands?.firstOrNull() as? COSName)?.let(fonts::requireWithinLimit)
        super.processOperator(operator, operands)
    }

    /** The font that [operator] is about to load by the [name] of a font or of a graphics state. */
    private fun fontOf(operator: Operator, name: COSName?): COSDictionary? {
        val named = resources?.cosObject
        return when (operator.name) {
            OperatorName.SET_FONT_AND_SIZE -> named?.getCOSDictionary(COSName.FONT)?.getDictionaryObject(name)
            OperatorName.SET_GRAPHICS_STATE_PARAMS ->
                named?.getCOSDictionary(COSName.EXT_G_STATE)?.getCOSDictionary(name)?.getCOSArray(COSName.FONT)?.takeIf { it.size() > 0 }?.getObject(0)
            else -> null
        } as? COSDictionary
    }

    // The parser logs a form that fails and goes on without its text.
    override fun operatorException(operator: Operator, operands: List<COSBase>?, e: IOException) {
        if (operator.name == OperatorName.DRAW_OBJECT && e !is MissingResourceException) throw e
        super.operatorException(operator, operands, e)
    }

    // The parser keeps every character of a page, with its place and font, until the page ends.
    override fun processTextPosition(position: TextPosition) {
        guard.checkTime()
        glyphChars += maxOf(1, position.unicode.length)
        if (glyphChars > limits.pageChars) {
            guard.stop("has more than maxPageChars = ${limits.pageChars} characters on page $currentPageNo")
        }
        super.processTextPosition(position)
    }
}

/** Decrypted streams go to a temporary file beyond this. */
private const val SCRATCH_IN_MEMORY = 16_000_000L
