@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.chart

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.openFile
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class DockerChartTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun chartComesBackAsPng() = runBlocking<Unit> {
        ChartImage.assumeAvailable("the test that a chart comes back")
        val model = scriptedModel()

        val (answer, opened) = chartSandbox(directory.resolve("results")).use { sandbox ->
            val agent = chartAgent(model, sandbox, sampleSheet(directory))
            val answer = agent.invoke("Chart the sales of each region.")
            answer to answer.files.map { file -> agent.openFile(answer.runId, file.id, owner = null)!!.use { it.readBytes() } }
        }

        // Holds the end of the program's stderr when it failed, so a missing /dev/shm or a refused exec shows here.
        val result = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        val said = "The tool returned: ${result.text}"
        println("D chartComesBackAsPng: OBSERVED " + result.text.lines().joinToString(" | ") { it.trim() }.take(1_000))
        assertFalse(result.isError, said)
        assertTrue("4 rows plotted" in result.text, said)
        assertEquals("The chart shows the sales of each region.", answer.text)

        val file = answer.files.singleOrNull() ?: error("The answer has ${answer.files.size} files, one was expected. $said")
        val bytes = opened.single()
        assertEquals("chart.png", file.name, said)
        assertEquals("image/png", file.mediaType, said)
        assertEquals(bytes.size.toLong(), file.bytes, said)
        val signature = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)
        assertContentEquals(signature, bytes.copyOf(8), "Not a PNG file. $said")
        // The first chunk is IHDR: length, type, width, height.
        assertEquals("IHDR", bytes.decodeToString(12, 16), said)
        val header = ByteBuffer.wrap(bytes, 16, 8)
        assertEquals(600 to 400, header.getInt() to header.getInt(), "6 x 4 inches at 100 dots per inch were asked for. $said")
    }
}
