package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutputTest {
    @TempDir
    lateinit var directory: Path

    private val into: Path by lazy { directory.resolve("into").createDirectories() }

    private val wrapped = listOf(TarEntry(".kait/exit", "003"), TarEntry(".kait/stdout", "printed"), TarEntry(".kait/stderr", "warned"))

    private fun read(entries: List<TarEntry>, maxBytes: Long = 1_000_000): ReturnedOutput =
        readOutputTar(ByteArrayInputStream(tar(wrapped + entries)), into, maxBytes)

    @Test
    fun tarReaderKeepsRegularFilesOnly() {
        val returned = read(
            listOf(
                TarEntry("out/", type = '5'),
                TarEntry("out/chart.png", "png bytes"),
                TarEntry("out/empty", type = '5'),
                TarEntry("out/r\u00e9sum\u00e9 1.txt", "text"),
            ),
        )

        assertEquals(3, returned.exitCode)
        assertEquals("printed", returned.stdout)
        assertEquals("warned", returned.stderr)
        assertTrue(returned.complete)
        assertEquals(0, returned.leftOut)
        assertEquals(listOf("chart.png", "r_sum__1.txt"), returned.files.map { it.name })
        val chart = returned.files.first()
        assertEquals("png bytes", chart.path.readText())
        assertEquals(9, chart.size)
        assertEquals("d013614dc14a37ee20fe92005737ab7d3427e7e93580ad56ef8a42205e7f7a4e", chart.sha256)
        assertTrue(returned.files.all { it.path.parent.startsWith(into) && it.name != it.path.name })
    }

    @Test
    fun tarReaderReportsAFullWorkDirectoryAndWhatTookTheSpace() {
        assertFalse(read(emptyList()).full, "An answer without the flag says nothing of a full directory.")
        assertFalse(read(listOf(TarEntry(".kait/full", "0"))).full)

        val returned = read(listOf(TarEntry(".kait/full", "1"), TarEntry("out/kept", "12345"), TarEntry("out/below/file", "123")))

        assertTrue(returned.full)
        assertEquals("printed".length + "warned".length.toLong(), returned.printedBytes)
        assertEquals(3, returned.leftOutBytes)
        val long = "x".repeat(MAX_PRINTED_BYTES + 10)
        val cut = readOutputTar(ByteArrayInputStream(output(long)), directory.resolve("long").createDirectories(), 10_000_000)
        assertEquals(long.length.toLong(), cut.printedBytes)
    }

    @Test
    fun tarReaderRefusesLinksDevicesAndPaths() {
        val refused = listOf(
            TarEntry("out/link", type = '2', link = "/etc/passwd"),
            TarEntry("out/hard", type = '1', link = "out/chart.png"),
            TarEntry("out/character", type = '3'),
            TarEntry("out/block", type = '4'),
            TarEntry("out/fifo", type = '6'),
            TarEntry("out/../../escaped", "x"),
            TarEntry("../escaped", "x"),
            TarEntry("/escaped", "x"),
            TarEntry("out/below/file", "x"),
            TarEntry("out/..", "x"),
            TarEntry("out/.hidden", "x"),
            TarEntry("elsewhere", "x"),
        )

        val returned = read(refused + TarEntry("out/same name", "first") + TarEntry("out/same_name", "second"))

        assertEquals(listOf("same_name" to "first"), returned.files.map { it.name to it.path.readText() })
        assertEquals(refused.size + 1, returned.leftOut)
        assertEquals(listOf("into"), directory.listDirectoryEntries().map { it.name })
        Files.walk(into).use { paths -> assertFalse(paths.anyMatch { Files.isSymbolicLink(it) }) }
    }

    @Test
    fun tarReaderStopsAtByteAndFileLimits() {
        val many = read((1..40).map { TarEntry("out/f$it", "x") })
        assertEquals(32, many.files.size)
        assertEquals(8, many.leftOut)

        val endless = object : InputStream() {
            var given = 0L
            override fun read(): Int {
                given++
                return 'x'.code
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                buffer.fill('x'.code.toByte(), offset, offset + length)
                given += length
                return length
            }
        }
        val start = tar(wrapped + TarEntry("out/kept", "whole"), ended = false) + tarHeader(TarEntry("out/huge", claimedSize = 7L shl 30))
        val other = directory.resolve("other").createDirectories()

        val cut = readOutputTar(SequenceInputStream(ByteArrayInputStream(start), endless), other, maxBytes = 1_000_000)

        assertFalse(cut.complete)
        assertEquals(listOf("kept"), cut.files.map { it.name })
        assertEquals(1, cut.leftOut)
        assertTrue(endless.given < 1_100_000, "read ${endless.given} bytes")
        val onDisk = Files.walk(other).use { paths -> paths.filter(Files::isRegularFile).mapToLong { it.fileSize() }.sum() }
        assertTrue(onDisk < 1_000, "$onDisk bytes stayed on disk")
    }

    @Test
    fun outputCutKeepsStartAndEndAndSaysSo() {
        assertEquals("short", cutMiddle("short", 1_000))
        val exact = "x".repeat(1_000)
        assertEquals(exact, cutMiddle(exact, 1_000))

        val cut = cutMiddle("START" + "x".repeat(50_000) + "END", 1_000)
        assertTrue(cut.length <= 1_000)
        assertTrue(cut.startsWith("START") && cut.endsWith("END"))
        assertContains(cut, "characters left out")

        val pairs = cutMiddle("\uD83D\uDCC8".repeat(5_000), 1_001)
        assertEquals(pairs, pairs.toByteArray().decodeToString())
    }
}
