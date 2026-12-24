@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SheetChatTest {
    @TempDir
    lateinit var directory: Path

    private val ann = Caller("ann")
    private val stored: Path by lazy { Files.createDirectory(directory.resolve("stored")) }
    private val uploads by lazy { Uploads(stored) }

    private fun workbook(rows: Int = 3): Path = directory.resolve("sales.xlsx").also { file ->
        XSSFWorkbook().use { book ->
            val sheet = book.createSheet("Sales 2024")
            sheet.createRow(0).apply { listOf("Region", "Net amount").forEachIndexed { at, name -> createCell(at).setCellValue(name) } }
            repeat(rows) { at ->
                sheet.createRow(at + 1).apply {
                    createCell(0).setCellValue(if (at % 2 == 0) "North" else "South")
                    createCell(1).setCellValue(10.5 + at)
                }
            }
            Files.newOutputStream(file).use(book::write)
        }
    }

    /** Runs the agent on [calls], each a tool and its arguments, and returns what it read for each. */
    private suspend fun outputs(caller: Caller, vararg calls: Pair<String, String>): List<Message.ToolOutput> {
        val fake = FakeModel.ofSteps(*calls.map { (tool, arguments) -> FakeStep.toolCall(tool, arguments) }.toTypedArray(), FakeStep.reply("Done."))
        sheetChat(fake, uploads).invoke("Look.", context = caller)
        return fake.requests.last().messages.filterIsInstance<Message.ToolOutput>()
    }

    /** Every file under the uploads' directory, so a folder a failed import left would show. */
    private fun databases() = Files.walk(stored).use { all -> all.filter(Files::isRegularFile).map { stored.relativize(it).toString() }.sorted().toList() }

    @Test
    fun `an uploaded workbook is stored and answers a question the model writes SQL for`() = runBlocking<Unit> {
        val import = uploads.store(ann, workbook()).single()
        assertEquals("Sales 2024" to "Sales_2024", import.sheet to import.table)
        assertEquals(listOf("Net amount" to "Net_amount"), import.renamed)
        assertEquals(3, import.rows)

        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("sheet_list"),
            FakeStep.toolCall("sheet_describe", """{"sheet":"Sales 2024"}"""),
            FakeStep.toolCall("sql_query", """{"sql":"SELECT Region, sum(Net_amount) FROM Sales_2024 GROUP BY Region ORDER BY 2 DESC"}"""),
            FakeStep.reply("The north sold 23."),
        )
        val answer = sheetChat(fake, uploads).invoke("Who sold the most?", context = ann)

        assertEquals("The north sold 23.", answer.text)
        val (sheets, columns, total) = fake.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertContains(sheets.text, "[\"Sales 2024\",4,2,\"\"]")
        assertContains(columns.text, "[\"Net amount\",\"decimal\",3,[10.5,11.5,12.5],\"\"]")
        assertContains(total.text, "[\"North\",23.0]\n[\"South\",11.5]")
    }

    @Test
    fun `a misspelt column is an error in both kits`() = runBlocking<Unit> {
        uploads.store(ann, workbook())

        val outputs = outputs(
            ann,
            "sheet_read" to """{"sheet":"Sales 2024","columns":["Net amuont"]}""",
            "sql_query" to """{"sql":"SELECT \"Net_amuont\" FROM Sales_2024"}""",
        )

        assertTrue(outputs.all { it.isError })
        assertContains(outputs[0].text, "The columns are: \"Region\", \"Net amount\".")
        assertContains(outputs[1].text, "no such column: Net_amuont")
    }

    @Test
    fun `a huge read comes in pages and an endless one is stopped`() = runBlocking<Unit> {
        uploads.store(ann, workbook(rows = 5_000))

        val (page, all, endless) = outputs(
            ann,
            "sheet_read" to """{"sheet":"Sales 2024"}""",
            "sql_query" to """{"sql":"SELECT * FROM Sales_2024"}""",
            "sql_query" to """{"sql":"WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM n) SELECT count(*) FROM n"}""",
        )

        assertContains(page.text, "Rows 1 to 100; this is not all of them.")
        assertContains(all.text, "Rows 1 to 100; more follow.")
        assertTrue(endless.isError)
        assertContains(endless.text, "stopped after 10s")
    }

    @Test
    fun `a failed import leaves no file and the earlier upload in use`() = runBlocking<Unit> {
        uploads.store(ann, workbook())
        val before = databases()
        val broken = Files.writeString(directory.resolve("broken.csv"), "a,b\n" + "1,2\n".repeat(10_000) + "3,\"never closed\n")

        val refused = assertFailsWith<KaitConfigurationException> { uploads.store(ann, broken) }

        assertEquals("KAIT-E232", refused.code)
        assertEquals(before, databases())
        assertContains(outputs(ann, "sheet_list" to "{}").single().text, "Sales 2024")
    }

    @Test
    fun `nobody reads the file of somebody else`() = runBlocking<Unit> {
        uploads.store(ann, workbook())

        val outputs = outputs(Caller("bob"), "sheet_list" to "{}", "sql_list_tables" to "{}")

        assertTrue(outputs.all { it.isError })
        outputs.forEach {
            assertContains(it.text, "The user has uploaded no file yet.")
            assertFalse("Sales" in it.text)
        }
    }
}
