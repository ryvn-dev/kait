package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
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
import kotlin.test.assertTrue

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

class AgentTest {

    @Test
    fun `simple invoke returns final answer`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Hello from the fake model.")
            systemPrompt = "You are helpful."
        }
        val result = agent.invoke("Hi")
        assertEquals("Hello from the fake model.", result.text)
        assertEquals(FinishReason.Stop, result.finishReason)
        assertEquals(15, result.usage.totalTokens)
    }

    @Test
    fun `tool calling loop runs end to end`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("It is sunny in Taipei."),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                    "Sunny in ${input.city}"
                }
            }
        }
        val result = agent.invoke("What's the weather in Taipei?")
        assertEquals("It is sunny in Taipei.", result.text)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("Sunny in Taipei", toolResult.text)
        assertEquals(false, toolResult.isError)
        assertEquals("get_weather", toolResult.toolName)
        assertEquals(2, fake.requests.size)
        assertEquals("get_weather", fake.requests.first().tools.single().name)
    }

    @Test
    fun `tool error is fed back and model recovers`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("explode", buildJsonObject { put("city", "X") }),
            FakeStep.reply("Recovered."),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("explode", "Always fails") { error("boom") }
            }
        }
        val result = agent.invoke("Go")
        assertEquals("Recovered.", result.text)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.text.contains("Tool 'explode' failed"), toolResult.text)
        assertEquals("explode", toolResult.toolName)
    }

    @Test
    fun `unknown tool is fed back as error`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("nope", buildJsonObject { }),
            FakeStep.reply("Sorry."),
        )
        val agent = createAgent { model = fake }
        val result = agent.invoke("Go")
        assertEquals("Sorry.", result.text)
        assertTrue(result.messages.filterIsInstance<Message.ToolOutput>().single().isError)
        assertEquals("nope", result.messages.filterIsInstance<Message.ToolOutput>().single().toolName)
    }

    @Test
    fun `maxSteps exceeded throws`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
        )
        val agent = createAgent {
            model = fake
            maxSteps = 2
            tools {
                readTool<WeatherInput>("loop", "Loops") { "again" }
            }
        }
        assertFailsWith<MaxStepsExceededException> { agent.invoke("Go") }
    }

    @Test
    fun `structured output parses reply`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("""{"label":"positive","score":0.9}""")
        }
        val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
        assertEquals(Sentiment("positive", 0.9), sentiment)
    }

    @Test
    fun `structured output strips code fences`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("```json\n{\"label\":\"negative\",\"score\":0.1}\n```")
        }
        val sentiment = agent.invoke<Sentiment>("Classify")
        assertEquals("negative", sentiment.label)
    }

    @Test
    fun `structured output failure throws`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("not json at all", "still not json")
        }
        assertFailsWith<StructuredOutputException> { agent.invoke<Sentiment>("Classify") }
    }

    @Test
    fun `structured output retries once with error feedback`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted(
                "not json at all",
                """{"label":"positive","score":0.9}""",
            )
        }
        val sentiment = agent.invoke<Sentiment>("Classify")
        assertEquals(Sentiment("positive", 0.9), sentiment)
    }

    @Test
    fun `checkpointer keeps thread memory across invokes`() = runTest {
        val fake = FakeModel { request ->
            val history = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
            ModelResponse(Message.Assistant("saw: $history"), Usage(1, 1), FinishReason.Stop)
        }
        val agent = createAgent {
            model = fake
            checkpointer = InMemoryCheckpointer()
        }
        agent.invoke("My name is Ryvn.", conversationId = "user-42")
        val second = agent.invoke("What's my name?", conversationId = "user-42")
        assertEquals("saw: My name is Ryvn.|What's my name?", second.text)
        val other = agent.invoke("What's my name?", conversationId = "someone-else")
        assertEquals("saw: What's my name?", other.text)
    }

    @Test
    fun `streaming emits tokens tool events and completion`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.replyChunks("Sunny ", "in Taipei."),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { "Sunny in ${it.city}" }
            }
        }
        val events = agent.stream("Weather?").toList()
        assertEquals(
            listOf(
                AgentEvent.ToolStarted("call_1", "get_weather", buildJsonObject { put("city", "Taipei") }),
                AgentEvent.ToolFinished("call_1", "get_weather", "Sunny in Taipei", false),
                AgentEvent.Token("Sunny "),
                AgentEvent.Token("in Taipei."),
            ),
            events.dropLast(1),
        )
        val completed = events.last() as AgentEvent.Completed
        assertEquals("Sunny in Taipei.", completed.text)
        assertEquals(FinishReason.Stop, completed.finishReason)
    }
}
