package dev.ryvn.kait.docs.guide.sql

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.time.Duration.Companion.seconds

// region sales-agent
@OptIn(ExperimentalKaitApi::class)
fun salesAgent(model: ChatModel, file: Path): SimpleAgent {
    val sales = ReadOnlyDatabase.sqlite(file)
    return createAgent {
        this.model = model
        tools { sqlTools { sales } }
    }
}
// endregion

// region workbook-agent
class Uploader(val tenant: String)

@OptIn(ExperimentalKaitApi::class)
fun workbookAgent(model: ChatModel, workbookOf: (Uploader) -> Path?): Agent<Uploader> = createAgent<Uploader> {
    this.model = model
    tools {
        sqlTools(maxRows = 50, timeout = 5.seconds) { uploader ->
            val file = workbookOf(uploader) ?: throw ToolException("sql", "No workbook has been uploaded yet.")
            ReadOnlyDatabase.sqlite(file)
        }
    }
}
// endregion

class SqlGuideTest {
    @TempDir
    lateinit var directory: Path

    private val total = """{"sql":"SELECT sum(amount) FROM sales"}"""

    private fun sales(): Path = directory.resolve("sales.db").also { file ->
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE sales(amount REAL)")
                it.execute("INSERT INTO sales VALUES (10.5), (5)")
            }
        }
    }

    private fun model() = FakeModel.ofSteps(FakeStep.toolCall("sql_query", total), FakeStep.reply("done"))

    private fun FakeModel.answer(): String = requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun `the sales agent reads the file it was built with`() = runBlocking {
        val model = model()
        salesAgent(model, sales()).invoke("What did we sell?")
        assertContains(model.answer(), "[15.5]")
    }

    @Test
    fun `the workbook agent reads the file of the tenant and says when there is none`() = runBlocking {
        val files = mapOf("ann" to sales())
        val found = model()
        workbookAgent(found) { files[it.tenant] }.invoke("What did we sell?", Uploader("ann"))
        assertContains(found.answer(), "[15.5]")

        val missing = model()
        workbookAgent(missing) { files[it.tenant] }.invoke("What did we sell?", Uploader("bob"))
        assertContains(missing.answer(), "No workbook has been uploaded yet.")
    }
}
