package dev.ryvn.kait.test

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.InMemoryCheckpointer
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.createAgent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

class ReadmeExamplesTest {

    @Test
    fun `quickstart invoke`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Coroutines are light-weight threads.")
            systemPrompt = "You are a helpful assistant."
        }
        val result = agent.invoke("Explain coroutines in one sentence.")
        assertEquals("Coroutines are light-weight threads.", result.text)
    }

    @Test
    fun `streaming events`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("a haiku here")
        }
        val lines = mutableListOf<String>()
        agent.stream("Write a haiku about Kotlin.").collect { event ->
            when (event) {
                is AgentEvent.Token -> lines += event.text
                is AgentEvent.ToolStarted -> lines += "[calling ${event.name}]"
                is AgentEvent.Completed -> lines += "[done: ${event.usage}]"
                else -> Unit
            }
        }
        assertEquals("a haiku here", lines.dropLast(1).joinToString(""))
        assertTrue(lines.last().startsWith("[done:"))
    }

    @Test
    fun `tools example`() = runTest {
        val weatherService = object {
            fun current(city: String) = "Sunny in $city"
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny in Taipei."),
            )
            systemPrompt = "You are a helpful assistant."
            tools {
                tool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                    weatherService.current(input.city)
                }
            }
        }
        val result = agent.invoke("What's the weather in Taipei?")
        assertEquals("Sunny in Taipei.", result.text)
    }

    @Test
    fun `middleware example`() = runTest {
        val logs = mutableListOf<String>()
        val audit = mutableListOf<String>()
        val metrics = mutableListOf<String>()
        val strongModel = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
        )
        val cheapModel = FakeModel.scripted("Sunny.")
        val agent = createAgent {
            model = strongModel
            systemPrompt = "You are a helpful assistant."
            tools {
                tool<WeatherInput>("get_weather", "Get weather") { "Sunny" }
            }
            middleware {
                beforeAgent { state ->
                    state.copy(
                        messages = state.messages.takeLast(20)
                            .dropWhile { it is Message.ToolResult },
                    )
                }
                beforeModel { state ->
                    logs += "step ${state.step}, ${state.messages.size} messages"
                    state
                }
                wrapModelCall { request, handler ->
                    handler(request.copy(model = if (request.step == 0) strongModel else cheapModel))
                }
                wrapToolCall { request, handler ->
                    audit += request.name
                    handler(request)
                }
                afterModel { state -> state }
                afterAgent { state ->
                    metrics += state.usage.toString()
                    state
                }
            }
        }
        val result = agent.invoke("Weather?")
        assertEquals("Sunny.", result.text)
        assertEquals(listOf("get_weather"), audit)
        assertEquals(2, logs.size)
        assertEquals(1, metrics.size)
    }

    @Test
    fun `retry middleware class example`() = runTest {
        class RetryMiddleware(private val maxRetries: Int = 3) : AgentMiddleware<Unit> {
            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse {
                var lastError: Exception? = null
                repeat(maxRetries) {
                    try {
                        return handler(request)
                    } catch (e: RateLimitException) {
                        lastError = e
                        delay(e.retryAfter)
                    }
                }
                throw lastError!!
            }
        }

        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.error(RateLimitException()),
                FakeStep.reply("Recovered."),
            )
            middleware { use(RetryMiddleware()) }
        }
        assertEquals("Recovered.", agent.invoke("Hi").text)
    }

    @Test
    fun `structured output example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("""{"label":"positive","score":0.95}""")
        }
        val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
        assertEquals("positive", sentiment.label)
    }

    @Test
    fun `conversation memory example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Nice to meet you, Ryvn.", "Your name is Ryvn.")
            checkpointer = InMemoryCheckpointer()
        }
        agent.invoke("My name is Ryvn.", threadId = "user-42")
        val result = agent.invoke("What's my name?", threadId = "user-42")
        assertEquals("Your name is Ryvn.", result.text)
    }

    @Test
    fun `fake model example`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("Hello from the fake model.")
        }
        val result = agent.invoke("Hi")
        assertEquals("Hello from the fake model.", result.text)
    }
}
