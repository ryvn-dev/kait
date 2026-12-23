@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import org.junit.jupiter.api.Assumptions.assumeTrue
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class PdfLimitsTest {
    @TempDir
    lateinit var dir: Path

    private val file get() = dir.resolve("upload.pdf")

    private fun overLimit(limit: String, read: suspend () -> PdfDocument) {
        val error = assertFailsWith<KaitConfigurationException> { runBlocking { read() } }
        assertEquals("KAIT-E237", error.code, error.toString())
        assertContains(error.message!!, limit)
    }

    private fun importThreads() = Thread.getAllStackTraces().keys.count { it.name == "kait-rag-pdf" }

    @Test
    fun `a file at each limit is read and one over it is refused with the name of the limit`() {
        file.pdf("Four", "Five!", "Six")
        val size = Files.size(file)
        val whole = runBlocking { readPdf("a", file, maxFileBytes = size, maxPages = 3, maxPageChars = 5) }
        assertEquals(3, whole.parts.size)
        overLimit("maxFileBytes") { readPdf("a", file, maxFileBytes = size - 1) }
        overLimit("maxPages") { readPdf("a", file, maxPages = 2) }
        overLimit("maxPageChars = 4 characters on page 2") { readPdf("a", file, maxPageChars = 4) }
        overLimit("maxChars") { readPdf("a", file, maxChars = 10) }
    }

    @Test
    fun `a page count that lies does not get more pages in`() {
        val pages = (3..12).joinToString(" ") { "$it 0 R" }
        val page = obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] >>")
        file.rawPdf(obj("<< /Type /Catalog /Pages 2 0 R >>"), obj("<< /Type /Pages /Kids [$pages] /Count 1 >>"), *Array(10) { page })

        overLimit("maxPages") { readPdf("a", file, maxPages = 9) }
    }

    @Test
    fun `a page that unpacks to far more than it takes is stopped, wherever it is unpacked`() {
        val bomb = deflatedSpaces(200)
        assertTrue(bomb.size < 300_000)
        overLimit("maxDecodedBytes") { readPdf("a", file.onePage(stream("/Filter /FlateDecode", bomb))) }

        // The parser logs a failed form and goes on: the page must not come back without it.
        val form = stream("/Type /XObject /Subtype /Form /BBox [0 0 9 9] /Filter /FlateDecode", bomb)
        file.onePage(stream("", obj(shown("The rent is 900.") + "/X1 Do")), "/XObject << /X1 6 0 R >>", form)
        overLimit("maxDecodedBytes") { readPdf("a", file) }

        // Packed twice, so that the first unpacking is small.
        val twice = deflated { out -> out("20 ".repeat(5_000_000).toByteArray() + ">".toByteArray()) }
        file.onePage(stream("/Filter [/FlateDecode /ASCIIHexDecode]", twice))
        overLimit("maxDecodedBytes") { readPdf("a", file, maxDecodedBytes = 60_000_000) }
    }

    @Test
    fun `a stream that says its rows are longer than the limit gets no memory for one`() {
        val packed = deflated { out -> out(shown("The rent is 900.").toByteArray()) }
        fun rows(columns: String, more: String = "") =
            file.onePage(stream("/Filter [/FlateDecode] /DecodeParms [<< /Predictor 12 /Columns $columns >>] $more", packed))

        overLimit("maxDecodedBytes") { readPdf("a", rows("200000000")) }
        overLimit("maxDecodedBytes") { readPdf("a", rows("8000000 /Colors 32 /BitsPerComponent 16")) }
        // Its length wraps around to 134,217,728 bytes in the parser, which also reads /DP before /DecodeParms.
        overLimit("maxDecodedBytes") { readPdf("a", rows("-3 /BitsPerComponent 1073741824")) }
        overLimit("maxDecodedBytes") { readPdf("a", rows("8", "/DP [<< /Predictor 12 /Columns 200000000 >>]")) }
    }

    @Test
    fun `an object stream that unpacks too far is stopped while the file is opened`() {
        val packed = deflated { out ->
            out("1 0 2 34 ".toByteArray() + "<< /Type /Catalog /Pages 2 0 R >> ".toByteArray() + "<< /Type /Pages /Kids [] /Count 0 >> ".toByteArray())
            repeat(200) { out(ByteArray(1_000_000) { ' '.code.toByte() }) }
        }
        val header = "%PDF-1.7\n".toByteArray()
        val objects = "3 0 obj\n".toByteArray() + stream("/Type /ObjStm /N 2 /First 9 /Filter /FlateDecode", packed) + "\nendobj\n".toByteArray()
        val at = header.size + objects.size
        fun entry(type: Int, field: Int, index: Int) = byteArrayOf(type.toByte(), (field shr 16).toByte(), (field shr 8).toByte(), field.toByte(), index.toByte())
        val table = entry(0, 0, 0) + entry(2, 3, 0) + entry(2, 3, 1) + entry(1, header.size, 0) + entry(1, at, 0)
        val xref = "4 0 obj\n".toByteArray() + stream("/Type /XRef /Size 5 /W [1 3 1] /Root 1 0 R", table) + "\nendobj\n".toByteArray()
        Files.write(file, header + objects + xref + "startxref\n$at\n%%EOF\n".toByteArray())

        overLimit("maxDecodedBytes") { readPdf("a", file) }
    }

    @Test
    fun `a page that calls itself over and over ends at the timeout`() {
        // Each form draws the next one twenty times.
        val forms = (6..16).map { number ->
            val next = if (number == 16) shown("x") else "/X Do ".repeat(20)
            stream("/Type /XObject /Subtype /Form /BBox [0 0 9 9] /Resources << /Font << /F1 5 0 R >> /XObject << /X ${number + 1} 0 R >> >>", obj(next))
        }
        file.onePage(stream("", obj("/X Do")), "/XObject << /X 6 0 R >>", *forms.toTypedArray())

        val took = measureTime {
            overLimit("timeout") { readPdf("a", file, maxPageChars = Int.MAX_VALUE, timeout = 1.seconds) }
        }

        assertTrue(took < 10.seconds, "$took")
        // The parser stopped with the call; its thread needs a moment to end.
        runBlocking { withinSeconds { importThreads() == 0 } }
    }

    @Test
    fun `a parser that does not look at the clock is left behind`() {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "A named pipe is made with mkfifo, which Windows lacks.")
        val pipe = dir.resolve("pipe")
        assertEquals(0, ProcessBuilder("mkfifo", pipe.toString()).start().waitFor())

        val took = measureTime { overLimit("timeout") { readPdf("a", pipe, timeout = 200.milliseconds) } }

        assertTrue(took < 5.seconds, "$took")
        assertEquals(1, importThreads())
        // Opening the other end lets the thread go.
        Files.newOutputStream(pipe).close()
        runBlocking { withinSeconds { importThreads() == 0 } }
    }

    @Test
    fun `cancelling the caller stops the import`() = runBlocking {
        val forms = (6..16).map { stream("/Type /XObject /Subtype /Form /BBox [0 0 9 9] /Resources << /XObject << /X ${it + 1} 0 R >> >>", obj("/X Do ".repeat(20))) }
        file.onePage(stream("", obj("/X Do")), "/XObject << /X 6 0 R >>", *forms.toTypedArray())
        val import = async(Dispatchers.Default) { readPdf("a", file, timeout = 60.seconds) }
        delay(500)

        val took = measureTime { import.cancelAndJoin() }

        assertTrue(took < 2.seconds, "$took")
        assertFailsWith<CancellationException> { import.await() }
        withinSeconds { importThreads() == 0 }
    }

    @Test
    fun `objects nested without end are damage, not a crash`() {
        val nested = "[".repeat(200_000)
        val catalog = obj("<< /Type /Catalog /Pages 2 0 R /X $nested >>")
        file.rawPdf(catalog, obj("<< /Type /Pages /Kids [] /Count 0 >>"))

        val error = assertFailsWith<KaitConfigurationException> { runBlocking { readPdf("a", file) } }

        assertEquals("KAIT-E236", error.code, error.toString())
    }

    private suspend fun withinSeconds(limit: Duration = 5.seconds, done: () -> Boolean) {
        val end = System.nanoTime() + limit.inWholeNanoseconds
        while (!done()) {
            assertTrue(System.nanoTime() < end, "not done within $limit")
            delay(20)
        }
    }
}
