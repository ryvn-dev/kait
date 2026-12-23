@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlToolsAgentTest {
    @TempDir
    lateinit var directory: Path

    private fun FakeModel.toolOutputs() = requests.last().messages.filterIsInstance<Message.ToolOutput>()

    @Test
    fun `an agent looks at the tables, repairs a wrong column and answers`() = runBlocking<Unit> {
        val sales = ReadOnlyDatabase.sqlite(directory.salesDatabase())
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("sql_list_tables"),
            FakeStep.toolCall("sql_query", """{"sql":"SELECT sum(amuont) FROM sales WHERE region = 'North'"}"""),
            FakeStep.toolCall("sql_describe_table", """{"table":"sales"}"""),
            FakeStep.toolCall("sql_query", """{"sql":"SELECT sum(amount) AS total FROM sales WHERE region = 'North'"}"""),
            FakeStep.reply("The north sold 15.5."),
        )
        val agent = createAgent {
            model = fake
            tools { sqlTools { sales } }
        }

        val result = agent.invoke("What did the north sell?")

        assertEquals("The north sold 15.5.", result.text)
        val (tables, wrong, columns, total) = fake.toolOutputs()
        assertContains(tables.text, "[\"sales\",\"table\"]")
        assertTrue(wrong.isError)
        assertEquals(
            "Error: KAIT-E104: The query failed and returned nothing: no such column: amuont. " +
                "Call sql_list_tables and sql_describe_table for the names.",
            wrong.text,
        )
        assertContains(columns.text, "[\"amount\",\"REAL\",\"\"]")
        assertFalse(total.isError)
        assertContains(total.text, "[15.5]")
    }

    @Test
    fun `a database that cannot be read ends as an error result without the path`() = runBlocking<Unit> {
        val file = directory.salesDatabase()
        val sales = ReadOnlyDatabase.sqlite(file)
        assertTrue(file.toFile().delete())
        val fake = FakeModel.ofSteps(FakeStep.toolCall("sql_list_tables"), FakeStep.reply("I cannot read the sales."))
        val agent = createAgent {
            model = fake
            tools { sqlTools { sales } }
        }

        agent.invoke("What did the north sell?")

        val output = fake.toolOutputs().single()
        assertTrue(output.isError)
        assertContains(output.text, "the details are kept from the model")
        assertFalse(directory.toString() in output.text)
    }

    @Test
    fun `a database that is refused ends the run`() = runBlocking<Unit> {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("sql_list_tables"))
            tools { sqlTools { ReadOnlyDatabase.sqlite(directory.resolve("missing.db")) } }
        }

        assertEquals("KAIT-E230", assertFailsWith<KaitConfigurationException> { agent.invoke("Hello") }.code)
    }
}
