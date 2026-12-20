package dev.ryvn.kait.test

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.Message
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class TestKitWeatherInput(val city: String)

// README "Testing without an API key": FakeModel can script tool calls,
// streaming chunks, and errors, so the full agent loop, middleware
// included, is testable offline. The scripted-reply snippet itself is
// ReadmeExamplesTest `fake model example`.
class ReadmeTestKitTest {

    @Test
    fun `scripted tool call runs the tool and the reply sees its output`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Sunny in Taipei."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<TestKitWeatherInput>("get_weather", "Get the current weather for a city") { input ->
                    "Sunny in ${input.city}"
                }
            }
        }
        val result = agent.invoke("What's the weather in Taipei?")
        assertEquals("Sunny in Taipei.", result.text)
        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("Sunny in Taipei"), outputs.map { it.text })
        assertTrue(outputs.none { it.isError })
    }

    @Test
    fun `scripted streaming chunks arrive as token events in order`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.replyChunks("Hel", "lo ", "there."))
        }
        val tokens = mutableListOf<String>()
        var completedText: String? = null
        agent.stream("Hi").collect { event ->
            when (event) {
                is AgentEvent.Token -> tokens += event.text
                is AgentEvent.Completed -> completedText = event.text
                else -> Unit
            }
        }
        assertEquals(listOf("Hel", "lo ", "there."), tokens)
        assertEquals("Hello there.", completedText)
    }

    @Test
    fun `scripted error fails the invoke with that exception`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(null, "provider is down")))
            maxRetries = 0
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("Hi") }
        assertTrue(error.message!!.contains("provider is down"), error.message)
    }

    @Test
    fun `middleware wraps the scripted tool loop offline`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny."),
            )
            tools {
                readTool<TestKitWeatherInput>("get_weather", "Get weather") { "Sunny" }
            }
            middleware {
                beforeModel { state ->
                    seen += "beforeModel step ${state.step}"
                    state
                }
                wrapToolCall { request, handler ->
                    seen += "wrapToolCall ${request.name}"
                    handler(request)
                }
                afterAgent { state ->
                    seen += "afterAgent"
                    state
                }
            }
        }
        assertEquals("Sunny.", agent.invoke("Weather?").text)
        assertEquals(
            listOf("beforeModel step 0", "wrapToolCall get_weather", "beforeModel step 1", "afterAgent"),
            seen,
        )
    }
}
