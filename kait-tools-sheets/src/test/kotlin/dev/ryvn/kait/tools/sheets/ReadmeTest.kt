package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

// region answer-about-upload
@OptIn(ExperimentalKaitApi::class)
suspend fun answerAboutUpload(model: ChatModel, upload: Path, database: Path, question: String): String {
    val sheets = SheetFile.open(upload)
    sheets.importTo(database)
    val sql = ReadOnlyDatabase.sqlite(database)
    val agent = createAgent {
        this.model = model
        tools {
            sheetTools { sheets }
            sqlTools { sql }
        }
    }
    return agent.invoke(question).text
}
// endregion

class ReadmeTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `the program of the README runs`() = runBlocking<Unit> {
        val fake = FakeModel.ofSteps(FakeStep.toolCall("sql_query", """{"sql":"SELECT sum(amount) FROM Sales"}"""), FakeStep.reply("35.5"))

        assertEquals("35.5", answerAboutUpload(fake, directory.salesWorkbook(), directory.resolve("sales.db"), "What was sold?"))
        assertContains(fake.requests.last().messages.last().toString(), "[35.5]")
    }

    @Test
    fun `the code in the README is this file's`() {
        val source = File("src/test/kotlin/dev/ryvn/kait/tools/sheets/ReadmeTest.kt").readText()
        val code = source.substringAfter("// region answer-about-upload\n").substringBefore("// endregion")

        val shown = File("README.md").readText().substringAfter("#answer-about-upload -->\n```kotlin\n").substringBefore("```")
        // The README shows the imports its reader needs above the code.
        val (imports, rest) = shown.lines().partition { it.startsWith("import ") }

        assertEquals(code, rest.joinToString("\n").trimStart('\n'))
        assertEquals(emptyList(), imports - source.lines().toSet())
    }
}
