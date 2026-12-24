@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.openFile
import dev.ryvn.kait.start
import dev.ryvn.kait.tools.code.CodeSandbox
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Needs a daemon and the chart image; `kait-tools-code/docker-tests.sh d` runs it. */
internal class DockerSheetChartTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun chartOfTheStoredRowsComesBackAsAFile() = runBlocking<Unit> {
        ChartImage.assumeAvailable("the test that a chart of an uploaded file comes back")
        val ann = Caller("ann")
        val uploads = Uploads(Files.createDirectory(directory.resolve("stored")))
        uploads.store(ann, Files.writeString(directory.resolve("sales.csv"), "region,amount\nNorth,10.5\nSouth,20\nNorth,5\n"))
        val model = scriptedModel(chart = true)

        val (answer, bytes) = CodeSandbox.docker(image = CHART_IMAGE, timeout = 60.seconds, results = directory.resolve("results")).use { sandbox ->
            val chat = sheetChat(model, uploads, sandbox, InMemoryExecutionStore())
            val turn = chat.start("Which region sold the most? Draw a chart of it.", ann, "run-1", owner = ann.owner) as Turn.Completed
            turn.result to turn.result.files.map { file -> chat.openFile("run-1", file.id, ann.owner)!!.use { it.readBytes() } }
        }

        // Holds the end of the program's stderr when it failed, so a database that could not be opened shows here.
        val result = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().last()
        val said = "The tool returned: ${result.text}"
        println("D chartOfTheStoredRowsComesBackAsAFile: OBSERVED " + result.text.lines().joinToString(" | ") { it.trim() }.take(1_000))
        assertFalse(result.isError, said)
        assertTrue("2 rows plotted" in result.text, said)
        assertEquals("South sold the most: 20.", answer.text)

        val file = answer.files.singleOrNull() ?: error("The answer has ${answer.files.size} files, one was expected. $said")
        assertEquals("chart.png" to "image/png", file.name to file.mediaType, said)
        val chart = bytes.single()
        assertEquals(file.bytes, chart.size.toLong(), said)
        val signature = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)
        assertContentEquals(signature, chart.copyOf(8), "Not a PNG file. $said")
        val header = ByteBuffer.wrap(chart, 16, 8)
        assertEquals(600 to 400, header.getInt() to header.getInt(), "6 x 4 inches at 100 dots per inch were asked for. $said")
    }
}
