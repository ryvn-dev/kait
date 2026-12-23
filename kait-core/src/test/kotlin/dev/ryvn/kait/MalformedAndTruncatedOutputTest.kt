package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
data class TruncatedSentiment(val label: String, val score: Double)

class MalformedAndTruncatedOutputTest {

    @Test
    fun `malformed tool arguments never execute the tool and feed back an error`() = runTest {
        var executed = false
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(
                name = "get_weather",
                argumentsError = "provider sent malformed or non-object JSON arguments: {city:",
            ),
            FakeStep.reply("I could not call the tool."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("get_weather", "Weather") {
                    executed = true
                    "Sunny"
                }
            }
        }
        val result = agent.invoke("Weather in Taipei?")
        assertEquals(false, executed)
        assertEquals("I could not call the tool.", result.text)
        val feedback = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(feedback.isError)
        assertTrue(feedback.text.contains("not valid JSON"))
        assertTrue(feedback.text.contains("matching its schema"))
    }

    @Test
    fun `malformed tool arguments throw when throwOnToolError is set`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "get_weather", argumentsError = "malformed"),
            )
            throwOnToolError = true
            tools {
                readTool<CityInput>("get_weather", "Weather") { "Sunny" }
            }
        }
        assertFailsWith<ToolException> { agent.invoke("Weather?") }
    }

    @Test
    fun `valid tool arguments still execute`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny in Taipei."),
            )
            tools {
                readTool<CityInput>("get_weather", "Weather") { input -> "Sunny in ${input.city}" }
            }
        }
        assertEquals("Sunny in Taipei.", agent.invoke("Weather?").text)
    }

    @Test
    fun `structured output truncated by LENGTH throws naming the fix`() = runTest {
        val agent = createAgent {
            structuredRepairAttempts = 0
            model = FakeModel.ofSteps(
                FakeStep.Reply(
                    text = "{\"label\":\"positive\",\"sco",
                    finishReason = FinishReason.Length,
                ),
            )
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<TruncatedSentiment>("Classify")
        }
        assertTrue(error.message!!.contains("truncated"))
        assertTrue(error.message!!.contains("max output tokens"))
    }

    @Test
    fun `plain invoke returns LENGTH finish reason visibly`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply(text = "partial ans", finishReason = FinishReason.Length),
            )
        }
        val result = agent.invoke("Long answer please")
        assertEquals("partial ans", result.text)
        assertEquals(FinishReason.Length, result.finishReason)
    }

    @Test
    fun `streaming LENGTH completes with LENGTH finish reason`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply(
                    text = "partial",
                    chunks = listOf("partial"),
                    finishReason = FinishReason.Length,
                ),
            )
        }
        val events = agent.stream("Long answer").toList()
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertEquals(FinishReason.Length, completed.finishReason)
    }

    @Test
    fun `tool call truncated by LENGTH is not executed`() = runTest {
        var executed = false
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(
                    name = "get_weather",
                    arguments = buildJsonObject { put("city", "Taipei") },
                    finishReason = FinishReason.Length,
                ),
                FakeStep.reply("Truncated."),
            )
            tools {
                readTool<CityInput>("get_weather", "Weather") {
                    executed = true
                    "Sunny"
                }
            }
        }
        assertEquals("Truncated.", agent.invoke("Weather?").text)
        assertEquals(false, executed)
    }

    @Test
    fun `concurrent runs on the same thread serialize with coherent history`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel { request ->
                delay(100)
                val lastUser = request.messages.filterIsInstance<Message.User>().last().text
                ModelResponse(Message.Assistant("reply to $lastUser"), Usage(), FinishReason.Stop)
            }
            this.checkpointer = checkpointer
        }
        val first = async { agent.invoke("first", conversationId = "t1") }
        val second = async { agent.invoke("second", conversationId = "t1") }
        assertEquals("reply to first", first.await().text)
        assertEquals("reply to second", second.await().text)
        val history = checkpointer.load("t1")
        assertEquals(
            listOf("first", "reply to first", "second", "reply to second"),
            history.map {
                when (it) {
                    is Message.User -> it.text
                    is Message.Assistant -> it.text
                    else -> "other"
                }
            },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `runs on different threads still run in parallel`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                delay(1000)
                ModelResponse(Message.Assistant("done"), Usage(), FinishReason.Stop)
            }
            checkpointer = InMemoryCheckpointer()
        }
        val start = testScheduler.currentTime
        val first = async { agent.invoke("a", conversationId = "t1") }
        val second = async { agent.invoke("b", conversationId = "t2") }
        first.await()
        second.await()
        assertEquals(1000, testScheduler.currentTime - start)
    }

    @Test
    fun `stream throws typed provider error mid-stream without Completed`() = runTest {
        val failingModel = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                throw ProviderException(503, "provider down")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                emit(ModelChunk(textDelta = "partial "))
                throw ProviderException(503, "provider down mid-stream")
            }
        }
        val agent = createAgent {
            model = failingModel
            maxRetries = 0
        }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<ProviderException> {
            agent.stream("Hi").collect { events += it }
        }
        assertEquals("KAIT-E301: provider down mid-stream", error.message)
        assertEquals(listOf<AgentEvent>(AgentEvent.Token("partial ")), events)
    }

    @Test
    fun `stream tool error is an event not a throw by default`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Tool failed, sorry."),
            )
            tools {
                readTool<CityInput>("get_weather", "Weather") { throw IllegalStateException("no data") }
            }
        }
        val events = agent.stream("Weather?").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertTrue(finished.isError)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun `checkpointer save failure throws with the completed answer attached`() = runTest {
        val failingCheckpointer = object : Checkpointer {
            override val versioning = CheckpointVersioning.LastWriterWins
            override suspend fun load(conversationId: String): List<Message> = emptyList()
            override suspend fun save(conversationId: String, messages: List<Message>) {
                throw IllegalStateException("disk full")
            }
        }
        val agent = createAgent {
            model = FakeModel.scripted("The answer.")
            checkpointer = failingCheckpointer
        }
        val error = assertFailsWith<CheckpointException> {
            agent.invoke("Question", conversationId = "t1")
        }
        assertEquals("The answer.", error.result.text)
        assertTrue(
            error.message!!.startsWith(
                "KAIT-E106: Run '${error.result.runId}' has its answer, but the checkpointer failed to save the history of " +
                    "conversation 't1': disk full. ",
            ),
            error.message,
        )
    }
}
