package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
data class CityInput(val city: String)

class ConcurrencyTest {

    private fun twoToolCallsModel(): FakeModel {
        var calls = 0
        return FakeModel {
            calls++
            if (calls == 1) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(
                            ToolCall("call_1", "slow", buildJsonObject { put("city", "A") }),
                            ToolCall("call_2", "slow", buildJsonObject { put("city", "B") }),
                        ),
                    ),
                    Usage(10, 5),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("done"), Usage(10, 5), FinishReason.Stop)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `tool calls in one step run in parallel and keep order`() = runTest {
        val agent = createAgent {
            model = twoToolCallsModel()
            tools {
                readTool<CityInput>("slow", "Slow tool") { input ->
                    delay(1000)
                    "result-${input.city}"
                }
            }
        }
        val start = testScheduler.currentTime
        val result = agent.invoke("Go")
        assertEquals(1000, testScheduler.currentTime - start)
        val toolResults = result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("result-A", "result-B"), toolResults.map { it.text })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `maxParallelTools bounds tool concurrency`() = runTest {
        val agent = createAgent {
            model = twoToolCallsModel()
            maxParallelTools = 1
            tools {
                readTool<CityInput>("slow", "Slow tool") { input ->
                    delay(1000)
                    "result-${input.city}"
                }
            }
        }
        val start = testScheduler.currentTime
        agent.invoke("Go")
        assertEquals(2000, testScheduler.currentTime - start)
    }

    @Test
    fun `timeout runs afterAgent hooks and rethrows`() = runTest {
        var afterAgentRan = false
        val agent = createAgent {
            model = FakeModel {
                delay(10.seconds)
                ModelResponse(Message.Assistant("late"), Usage(), FinishReason.Stop)
            }
            timeout = 100.milliseconds
            middleware {
                afterAgent { state ->
                    afterAgentRan = true
                    state
                }
            }
        }
        val error = assertFailsWith<KaitTimeoutException> { agent.invoke("Hi") }
        assertEquals(100.milliseconds, error.timeout)
        assertTrue(error.message!!.contains("timed out after"))
        assertTrue(afterAgentRan)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancellation runs afterAgent hooks and propagates`() = runTest {
        var afterAgentRan = false
        val agent = createAgent {
            model = FakeModel {
                delay(10.seconds)
                ModelResponse(Message.Assistant("late"), Usage(), FinishReason.Stop)
            }
            middleware {
                afterAgent { state ->
                    delay(50)
                    afterAgentRan = true
                    state
                }
            }
        }
        val deferred = async { agent.invoke("Hi") }
        runCurrent()
        deferred.cancel()
        advanceTimeBy(1000)
        assertFailsWith<CancellationException> { deferred.await() }
        assertTrue(afterAgentRan)
    }

    @Test
    fun `afterAgent failure is suppressed onto primary failure`() = runTest {
        val agent = createAgent {
            model = FakeModel { throw ProviderException(503, "provider down") }
            middleware {
                afterAgent { throw IllegalStateException("cleanup failed") }
            }
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("Hi") }
        assertEquals(listOf("cleanup failed"), error.suppressed.filterNot { it is ProviderException }.map { it.message })
    }

    @Test
    fun `checkpointer copies at boundaries`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val messages = mutableListOf<Message>(Message.User("hi"))
        checkpointer.save("t1", messages)
        messages.add(Message.User("mutated after save"))
        val loaded = checkpointer.load("t1")
        assertEquals(1, loaded.size)
        val mutation = runCatching {
            (loaded as MutableList).add(Message.User("mutated after load"))
        }
        assertTrue(mutation.isFailure)
        assertEquals(1, checkpointer.load("t1").size)
    }

    @Test
    fun `message history round trips through JSON`() {
        val history: List<Message> = listOf(
            Message.System("You are helpful."),
            Message.User("Weather?"),
            Message.Assistant(
                "",
                listOf(ToolCall("call_1", "get_weather", buildJsonObject { put("city", "Taipei") })),
            ),
            Message.ToolOutput("call_1", "Sunny in Taipei"),
            Message.Assistant("It is sunny in Taipei."),
        )
        val json = Json.encodeToString(ListSerializer(Message.serializer()), history)
        val decoded = Json.decodeFromString(ListSerializer(Message.serializer()), json)
        assertEquals(history, decoded)
    }
}
