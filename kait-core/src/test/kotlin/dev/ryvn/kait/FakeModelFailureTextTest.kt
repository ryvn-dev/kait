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
import kotlin.test.assertFailsWith

@Serializable
private data class FailureCityInput(val city: String)

@Serializable
private data class FailureCountInput(val count: Int)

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
        assertEquals("Error: Unknown tool 'nope'. Tools you can call: lookup.", toolOutput.text)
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

    @Test
    fun `lenient argument parsing coerces scalars and only null for a required field fails`() = runTest {
        val cases = listOf(
            Triple("lookup", buildJsonObject { put("city", 42) }, "city=42" to false),
            Triple("lookup", buildJsonObject { put("city", true) }, "city=true" to false),
            Triple("count", buildJsonObject { put("count", "42") }, "count=42" to false),
            Triple(
                "lookup",
                buildJsonObject { put("city", kotlinx.serialization.json.JsonNull) },
                ("Error: KAIT-E104: Could not parse arguments for tool 'lookup': " +
                    "Expected string value for a non-null key 'city', got null literal instead at path: $.city") to true,
            ),
        )
        for ((tool, arguments, expected) in cases) {
            var toolRuns = 0
            val model = FakeModel.ofSteps(
                FakeStep.toolCall(tool, arguments),
                FakeStep.reply("Done."),
            )
            val agent = createAgent {
                this.model = model
                tools {
                    readTool<FailureCityInput>("lookup", "Lookup") { input ->
                        toolRuns++
                        "city=${input.city}"
                    }
                    readTool<FailureCountInput>("count", "Count") { input ->
                        toolRuns++
                        "count=${input.count}"
                    }
                }
            }
            agent.invoke("Weather?")
            val toolOutput = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
            assertEquals(expected.first, toolOutput.text, "$tool $arguments")
            assertEquals(expected.second, toolOutput.isError, "$tool $arguments")
            assertEquals(if (expected.second) 0 else 1, toolRuns, "$tool $arguments")
        }
    }
}
