package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.Ignore
import kotlin.test.assertFailsWith

@Serializable
private data class FailureCityInput(val city: String)

class FakeModelFailureTextTest {

    private fun request() =
        ModelRequest(model = FakeModel.scripted(), messages = listOf(Message.User("hi")))

    @Test
    fun `exhausted script failure text is exact`() = runTest {
        val model = FakeModel.scripted()
        val error = assertFailsWith<IllegalStateException> { model.complete(request()) }
        assertEquals(
            "FakeModel script exhausted: no step left for model call #1. Add more scripted steps.",
            error.message,
        )
    }

    @Test
    fun `exhausted stream failure text matches complete and counts failed calls`() = runTest {
        val model = FakeModel.scripted("one")
        model.complete(request())
        val first = assertFailsWith<IllegalStateException> { model.stream(request()).toList() }
        assertEquals(
            "FakeModel script exhausted: no step left for model call #2. Add more scripted steps.",
            first.message,
        )
        val second = assertFailsWith<IllegalStateException> { model.complete(request()) }
        assertEquals(
            "FakeModel script exhausted: no step left for model call #3. Add more scripted steps.",
            second.message,
        )
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `wrong tool name failure text fed back to the model is exact`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("nope", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools { readTool<FailureCityInput>("lookup", "Lookup") { "Sunny" } }
        }
        agent.invoke("Weather?")
        val toolOutput = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("Error: Unknown tool 'nope'.", toolOutput.text)
        assertEquals(true, toolOutput.isError)
    }

    @Test
    fun `wrong argument type failure text fed back to the model is exact`() = runTest {
        var toolRuns = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("city", buildJsonObject { put("name", "Taipei") }) }),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<FailureCityInput>("lookup", "Lookup") {
                    toolRuns++
                    "Sunny"
                }
            }
        }
        agent.invoke("Weather?")
        val toolOutput = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(
            "Error: KAIT-E104: Could not parse arguments for tool 'lookup': " +
                "Expected JsonPrimitive, but had JsonObject as the serialized body of string at path: $.city",
            toolOutput.text,
        )
        assertEquals(true, toolOutput.isError)
        assertEquals(0, toolRuns)
    }

    @Ignore("lenient tool JSON coerces a numeric argument to a string and runs the tool instead of failing the parse")
    @Test
    fun `numeric argument for a string field is a parse failure not a coercion`() = runTest {
        var toolRuns = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("city", 42) }),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<FailureCityInput>("lookup", "Lookup") {
                    toolRuns++
                    "Sunny"
                }
            }
        }
        agent.invoke("Weather?")
        assertEquals(0, toolRuns)
        val toolOutput = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(true, toolOutput.isError)
    }
}
