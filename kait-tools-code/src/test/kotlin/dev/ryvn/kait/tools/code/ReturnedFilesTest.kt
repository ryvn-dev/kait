@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openFile
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** What becomes of the files a program returned when the application passes no `onFile`. */
class ReturnedFilesTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(500) { it.toByte() }

    private fun model() = FakeModel.byRound(FakeStep.toolCalls(FakeStep.toolCall("run_python", """{"code":"draw()"}""")), FakeStep.reply("Done."))

    private fun FakeModel.read(): String = requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun withoutOnFileEachReturnedFileIsKeptForTheRunAndNamedInTheResult() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(stdout = "drawn\n", files = mapOf("chart.png" to png, "notes.txt" to "two lines".toByteArray())))
        val model = model()
        val agent = createAgent {
            this.model = model
            tools { codeTools(sandbox) }
        }

        val result = agent.invoke("Draw the sales")

        assertEquals(listOf("chart.png" to "image/png", "notes.txt" to "application/octet-stream"), result.files.map { it.name to it.mediaType })
        val chart = result.files.first()
        assertEquals(png.size.toLong(), chart.bytes)
        assertContentEquals(png, agent.openFile(result.runId, chart.id, owner = null)!!.use { it.readBytes() })
        assertContains(model.read(), "Files kept: chart.png")
        assertContains(model.read(), "[file chart.png, image/png, ${png.size} bytes]")
    }

    @Test
    fun withOnFileTheApplicationGetsTheFilesAndNoneIsKeptForTheRun() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(files = mapOf("chart.png" to png)))
        val got = mutableListOf<String>()
        val files = InMemoryFileStore()
        val agent = createAgent {
            model = model()
            fileStore = files
            tools { codeTools(sandbox, onFile = { _, file -> got += file.name }) }
        }

        val result = agent.invoke("Draw the sales")

        assertEquals(listOf("chart.png"), got)
        assertEquals(emptyList(), result.files)
        assertEquals(emptyList(), files.saved(Instant.MAX, limit = 10))
    }

    @Test
    fun filesOfAProgramThatFailedAreNotKeptForTheRun() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(stderr = "boom\n", exit = 1, files = mapOf("chart.png" to png)))
        val model = model()
        val files = InMemoryFileStore()
        val agent = createAgent {
            this.model = model
            fileStore = files
            tools { codeTools(sandbox) }
        }

        val result = agent.invoke("Draw the sales")

        assertContains(model.read(), "boom")
        assertEquals(emptyList(), result.files)
        assertEquals(emptyList(), files.saved(Instant.MAX, limit = 10), "an error result names no file, so none is kept")
    }

    @Test
    fun moreFilesThanTheRunMayKeepIsAnErrorResultThatNamesTheLimit() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(files = mapOf("a.png" to png, "b.png" to png + 1, "c.png" to png + 2)))
        val model = model()
        val agent = createAgent {
            this.model = model
            maxFilesPerRun = 2
            tools { codeTools(sandbox) }
        }

        val result = agent.invoke("Draw the sales")

        assertContains(model.read(), "maxFilesPerRun")
        assertEquals(emptyList(), result.files)
    }

    @Test
    fun calledOutsideARunTheToolReturnsItsTextAndKeepsNoFile() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(stdout = "drawn\n", files = mapOf("chart.png" to png)))

        val text = sandbox.kit().run("draw()")

        assertContains(text, "Files kept: chart.png (image/png, ${png.size} bytes)")
    }
}
