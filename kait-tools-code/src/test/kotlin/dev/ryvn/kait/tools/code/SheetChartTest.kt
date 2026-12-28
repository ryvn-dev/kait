@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.Turn
import dev.ryvn.kait.examples.sheets.CHART_PROGRAM
import dev.ryvn.kait.examples.sheets.Caller
import dev.ryvn.kait.examples.sheets.TOTALS
import dev.ryvn.kait.examples.sheets.Uploads
import dev.ryvn.kait.examples.sheets.scriptedModel
import dev.ryvn.kait.examples.sheets.sheetChat
import dev.ryvn.kait.openFile
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The data chat of `examples/sheet-chat` with its chart step, on the fake docker: an upload, a question the model answers
 * with SQL, a chart its program draws from the same rows, and the chart as a file of the answer, before and after a restart.
 */
class SheetChartTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(500) { it.toByte() }
    private val ann = Caller("ann")
    private val bob = Caller("bob")
    private val stored: Path by lazy { Files.createDirectory(directory.resolve("stored")) }

    private fun upload(): Path = Files.writeString(directory.resolve("sales.csv"), "region,amount\nNorth,10.5\nSouth,20\nNorth,5\n")

    /** A store over the one database file, as each process opens its own. */
    private suspend fun runs(): JdbcExecutionStore =
        JdbcExecutionStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("runs.db")}" }, JdbcDialect.Sqlite).also { it.createSchema() }

    private fun drawing(): CodeSandbox = fixture.started().also {
        fixture.docker.answer("start", output(stdout = "2 rows plotted\n", files = mapOf("chart.png" to png)))
    }

    private fun FakeModel.read(): List<Message.ToolOutput> = requests.last().messages.filterIsInstance<Message.ToolOutput>()

    @Test
    fun aQuestionIsAnsweredFromTheStoredRowsAndItsChartIsAFileOfTheAnswer() = runBlocking<Unit> {
        val uploads = Uploads(stored)
        uploads.store(ann, upload())
        val model = scriptedModel(chart = true)
        val chat = sheetChat(model, uploads, drawing(), runs())

        val answer = (chat.start("Which region sold the most? Draw a chart of it.", ann, "run-1", owner = ann.owner) as Turn.Completed).result

        assertEquals("South sold the most: 20.", answer.text)
        val (_, rows, drawn) = model.read()
        assertContains(rows.text, "[\"South\",20.0]\n[\"North\",15.5]")
        assertContains(drawn.text, "2 rows plotted")
        assertContains(drawn.text, "[file chart.png, image/png, ${png.size} bytes]")
        // The program found a copy of this caller's database, and nothing else, in /work/in.
        val sent = untar(fixture.docker.calls("start").single().stdin)
        assertEquals(listOf("main.py", "in/rows.db"), sent.map { it.first })
        assertEquals(CHART_PROGRAM, sent[0].second)
        assertEquals("SQLite format 3", sent[1].second.take(15))

        val chart = answer.files.single()
        assertEquals(Triple("chart.png", "image/png", png.size.toLong()), Triple(chart.name, chart.mediaType, chart.bytes))
        assertContentEquals(png, chat.openFile("run-1", chart.id, ann.owner)!!.use { it.readBytes() })
        assertNull(chat.openFile("run-1", chart.id, bob.owner), "another user's turn has no such file")
        assertEquals("KAIT-E222", assertFailsWith<KaitException> { chat.openFile("run-1", chart.id, owner = null) }.code)
    }

    @Test
    fun afterARestartTheChartOfAnEarlierAnswerOpensAndAQuestionIsAnsweredFromTheStoredRows() = runBlocking<Unit> {
        Uploads(stored).store(ann, upload())
        val before = drawing()
        val first = sheetChat(scriptedModel(chart = true), Uploads(stored), before, runs())
        val chart = (first.start("Draw the regions.", ann, "run-1", owner = ann.owner) as Turn.Completed).result.files.single()
        before.close()

        // What a new process has: its own objects over the same directory and the same database file.
        val model = FakeModel.ofSteps(FakeStep.toolCall("sql_query", buildJsonObject { put("sql", TOTALS) }), FakeStep.reply("South."))
        val second = sheetChat(model, Uploads(stored), drawing(), runs())

        assertContentEquals(png, second.openFile("run-1", chart.id, ann.owner)!!.use { it.readBytes() })
        assertNull(second.openFile("run-1", chart.id, bob.owner))
        val answer = (second.start("Which region sold the most?", ann, "run-2", owner = ann.owner) as Turn.Completed).result
        assertEquals("South.", answer.text)
        assertContains(model.read().single().text, "[\"South\",20.0]\n[\"North\",15.5]")
    }
}
