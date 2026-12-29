@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.files

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UserInput
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.deleteUnnamedFiles
import dev.ryvn.kait.invoke
import dev.ryvn.kait.messageFile
import dev.ryvn.kait.openFile
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.toolFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

// region receipt
suspend fun totalOf(agent: SimpleAgent, receipt: Path): String =
    agent.invoke(UserInput("What did I pay in total?", listOf(InputFile.of(receipt)))).text
// endregion

// region chart-agent
@Serializable
class ChartRequest(val of: String)

fun chartAgent(model: ChatModel, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            val chart = toolFile(draw(request), name = "chart.png")
            ToolContent("A chart of ${request.of}.").withParts(listOf(chart))
        }
    }
}
// endregion

fun shortChartAgent(model: ChatModel, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            // region hand-over
            ToolContent("A chart of ${request.of}.").withParts(listOf(toolFile(draw(request)))) // 1: a tool hands the file over
            // endregion
        }
    }
}

suspend fun download(agent: SimpleAgent, response: OutputStream) {
    val result = agent.invoke("Chart the sales by month")
    // region read
    val chart = result.files.single() // 2: what the run made
    agent.openFile(result.runId, chart.id, owner = null)?.use { it.copyTo(response) } // 3: the bytes, or null
    // endregion
}

// region stored
fun storedChartAgent(model: ChatModel, dataSource: DataSource, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    executionStore = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            ToolContent("A chart of ${request.of}.").withParts(listOf(toolFile(draw(request), name = "chart.png")))
        }
    }
}

suspend fun chartFor(agent: SimpleAgent, owner: TurnOwner, runId: String, response: OutputStream) {
    val turn = agent.start("Chart the sales by month", runId, owner = owner)
    val chart = (turn as Turn.Completed).result.files.single()
    agent.openFile(runId, chart.id, owner)?.use { it.copyTo(response) }
}
// endregion

fun limitedChartAgent(model: ChatModel, draw: (ChartRequest) -> ByteArray): SimpleAgent = createAgent {
    this.model = model
    // region limits
    maxFileBytes = 4L * 1024 * 1024
    maxFilesPerRun = 8
    maxFileBytesPerRun = 16L * 1024 * 1024
    fileMediaTypes = setOf("image/png", "application/pdf")
    // endregion
    tools {
        readTool<ChartRequest, ToolContent>("make_chart", "Draws a chart") { request ->
            ToolContent("A chart of ${request.of}.").withParts(listOf(toolFile(draw(request), name = "chart.png")))
        }
    }
}

suspend fun cleanUp(store: JdbcExecutionStore) {
    // region clean-up
    val before = Instant.now().minus(Duration.ofDays(30))
    do {
        val runs = store.deleteFinishedRuns(before, limit = 500)
    } while (runs == 500)
    do {
        val files = deleteUnnamedFiles(store, store.fileStore, savedBefore = before, limit = 500)
    } while (files == 500)
    // endregion
}

class FilesGuideTest {
    @TempDir
    lateinit var directory: Path

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(3000) { it.toByte() }

    private fun model() = FakeModel.byRound(
        FakeStep.toolCalls(FakeStep.toolCall("make_chart", """{"of":"sales by month"}""")),
        FakeStep.reply("The chart is ready."),
    )

    @Test
    fun `the three lines - a tool hands a file over and the caller reads its bytes`(): Unit = runBlocking {
        val model = model()
        val response = ByteArrayOutputStream()

        download(shortChartAgent(model) { png }, response)

        assertContentEquals(png, response.toByteArray())
        val read = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
        assertEquals("A chart of sales by month.\n\n[file, image/png, ${png.size} bytes]", read)
    }

    @Test
    fun `a receipt goes to the model with the question, and the caller can read it again`(): Unit = runBlocking {
        var seen: ByteArray? = null
        lateinit var part: FileContentPart
        val agent = createAgent(
            FakeModel { request ->
                part = request.messages.filterIsInstance<Message.User>().single().parts.single() as FileContentPart
                seen = messageFile(part)
                ModelResponse(Message.Assistant("12.50"))
            },
        ) {}

        assertEquals("12.50", totalOf(agent, directory.resolve("receipt.png").apply { writeBytes(png) }))

        assertContentEquals(png, seen)
        assertEquals("receipt.png" to "image/png", part.name to part.mediaType)
        assertContentEquals(png, agent.openFile(part.run!!, part.id, owner = null)!!.use { it.readBytes() })
    }

    @Test
    fun `the model reads one line for the file and never its bytes`(): Unit = runBlocking {
        val model = model()

        val result = chartAgent(model) { png }.invoke("Chart the sales by month")

        val read = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
        assertEquals("A chart of sales by month.\n\n[file chart.png, image/png, ${png.size} bytes]", read)
        assertEquals("chart.png", result.files.single().name)
    }

    @Test
    fun `with a JDBC execution store nothing more is set, and the owner reads the file`(): Unit = runBlocking {
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" }
        JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).createSchema()
        val agent = storedChartAgent(model(), dataSource) { png }
        val alice = TurnOwner("alice", "acme")
        val response = ByteArrayOutputStream()

        chartFor(agent, alice, "run-1", response)

        assertContentEquals(png, response.toByteArray())
        val chart = assertIs<Turn.Completed>(storedChartAgent(model(), dataSource) { png }.start("Chart", "run-2", owner = alice)).result.files.single()
        assertNull(agent.openFile("run-2", chart.id, TurnOwner("bob", "acme")), "another owner reads nothing")
        cleanUp(JdbcExecutionStore(dataSource, JdbcDialect.Sqlite))
        assertContentEquals(png, agent.openFile("run-2", chart.id, alice)!!.use { it.readBytes() })
    }

    @Test
    fun `a file over a limit is an error result that names the limit`(): Unit = runBlocking {
        val model = model()

        val result = limitedChartAgent(model) { ByteArray(5 * 1024 * 1024) }.invoke("Chart the sales by month")

        val read = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
        assertContains(read, "maxFileBytes")
        assertEquals(emptyList(), result.files)
    }
}
