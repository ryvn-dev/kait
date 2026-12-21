package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class FailingToolInput(val city: String)

class ThrowOnToolErrorOutcomesTest {

    private fun agent(throwOnError: Boolean, model: FakeModel): SimpleAgent = createAgent {
        this.model = model
        throwOnToolError = throwOnError
        tools {
            readTool<FailingToolInput>("explode", "Always fails") { error("boom") }
        }
    }

    private fun model(): FakeModel = FakeModel.ofSteps(
        FakeStep.toolCall("explode", buildJsonObject { put("city", "X") }),
        FakeStep.reply("Recovered."),
    )

    @Test
    fun `same failing tool is fed back to the model when throwOnToolError is false`() = runTest {
        val model = model()
        val result = agent(throwOnError = false, model = model).invoke("Go")
        assertEquals("Recovered.", result.text)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.text.contains("Tool 'explode' failed"), toolResult.text)
        assertEquals("explode", toolResult.toolName)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `same failing tool fails the run when throwOnToolError is true`() = runTest {
        val model = model()
        val error = assertFailsWith<ToolException> {
            agent(throwOnError = true, model = model).invoke("Go")
        }
        assertEquals("explode", error.toolName)
        assertEquals("KAIT-E104", error.code)
        assertEquals(1, model.requests.size)
    }
}
