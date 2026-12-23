package dev.ryvn.kait

import dev.ryvn.kait.core.ModelCallLimitMiddleware
import dev.ryvn.kait.core.RetryMiddleware
import dev.ryvn.kait.core.ToolCallLimitMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class MiddlewareTest {

    private fun recordingMiddleware(name: String, events: MutableList<String>): AgentMiddleware<Unit> =
        object : AgentMiddleware<Unit> {
            override suspend fun beforeAgent(state: AgentState, context: Unit): AgentState {
                events += "$name.beforeAgent"
                return state
            }

            override suspend fun beforeModel(state: AgentState, context: Unit): AgentState {
                events += "$name.beforeModel"
                return state
            }

            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse {
                events += "$name.wrapModelCall.in"
                val response = handler(request)
                events += "$name.wrapModelCall.out"
                return response
            }

            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult {
                events += "$name.wrapToolCall.in"
                val result = handler(request)
                events += "$name.wrapToolCall.out"
                return result
            }

            override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: Unit): AgentState {
                events += "$name.afterModel"
                return state
            }

            override suspend fun afterAgent(state: AgentState, context: Unit): AgentState {
                events += "$name.afterAgent"
                return state
            }
        }

    @Test
    fun `six hooks fire in correct order with two middleware`() = runTest {
        val events = mutableListOf<String>()
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" }
            }
            middleware {
                use(recordingMiddleware("A", events))
                use(recordingMiddleware("B", events))
            }
        }
        agent.invoke("Weather?")
        assertEquals(
            listOf(
                "A.beforeAgent", "B.beforeAgent",
                "A.beforeModel", "B.beforeModel",
                "A.wrapModelCall.in", "B.wrapModelCall.in",
                "B.wrapModelCall.out", "A.wrapModelCall.out",
                "B.afterModel", "A.afterModel",
                "A.wrapToolCall.in", "B.wrapToolCall.in",
                "B.wrapToolCall.out", "A.wrapToolCall.out",
                "A.beforeModel", "B.beforeModel",
                "A.wrapModelCall.in", "B.wrapModelCall.in",
                "B.wrapModelCall.out", "A.wrapModelCall.out",
                "B.afterModel", "A.afterModel",
                "B.afterAgent", "A.afterAgent",
            ),
            events,
        )
    }

    @Test
    fun `dsl lambda hooks run`() = runTest {
        val events = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware {
                beforeAgent { state -> events += "beforeAgent"; state }
                beforeModel { state -> events += "beforeModel"; state }
                afterModel { state -> events += "afterModel"; state }
                afterAgent { state -> events += "afterAgent"; state }
            }
        }
        agent.invoke("Hi")
        assertEquals(listOf("beforeAgent", "beforeModel", "afterModel", "afterAgent"), events)
    }

    @Test
    fun `wrapToolCall can audit and block`() = runTest {
        val audited = mutableListOf<String>()
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Blocked, sorry."),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" }
            }
            middleware {
                wrapToolCall { request, _ ->
                    audited += request.name
                    ToolResult(request.call.id, "Blocked by policy.", isError = true)
                }
            }
        }
        val result = agent.invoke("Weather?")
        assertEquals(listOf("get_weather"), audited)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("Blocked by policy.", toolResult.text)
        assertEquals(true, toolResult.isError)
    }

    @Test
    fun `wrapModelCall can swap model`() = runTest {
        val strong = FakeModel.scripted("from strong")
        val cheap = FakeModel.scripted("from cheap")
        val agent = createAgent {
            model = strong
            middleware {
                wrapModelCall { request, handler ->
                    handler(request.withModel(cheap))
                }
            }
        }
        assertEquals("from cheap", agent.invoke("Hi").text)
        assertEquals(0, strong.requests.size)
        assertEquals(1, cheap.requests.size)
    }

    @Test
    fun `retry middleware retries on rate limit`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.error(RateLimitException(retryAfter = 1.milliseconds)),
            FakeStep.error(RateLimitException(retryAfter = 1.milliseconds)),
            FakeStep.reply("Finally."),
        )
        val agent = createAgent {
            model = fake
            middleware { use(RetryMiddleware(maxRetries = 3)) }
        }
        assertEquals("Finally.", agent.invoke("Hi").text)
        assertEquals(3, fake.requests.size)
    }

    @Test
    fun `retry middleware gives up after max retries`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.error(RateLimitException(retryAfter = 1.milliseconds)),
            FakeStep.error(RateLimitException(retryAfter = 1.milliseconds)),
        )
        val agent = createAgent {
            model = fake
            middleware { use(RetryMiddleware(maxRetries = 1)) }
        }
        assertFailsWith<RateLimitException> { agent.invoke("Hi") }
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `model call limit stops runaway loop`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("loop", "Loops") { "again" }
            }
            middleware { use(ModelCallLimitMiddleware(maxModelCalls = 2)) }
        }
        val stopped = assertFailsWith<LimitExceededException> { agent.stream("Go", Unit, "r1", null).toList() }
        assertTrue(
            stopped.message!!.startsWith(
                "KAIT-E102: Model call limit of 2 reached in run 'r1' ('modelCalls#1', set by modelCallLimitMiddleware), so " +
                    "the next call was not made. ",
            ),
            stopped.message,
        )
    }

    @Test
    fun `tool call limit stops runaway loop`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
            FakeStep.toolCall("loop", buildJsonObject { put("city", "X") }),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<WeatherInput>("loop", "Loops") { "again" }
            }
            middleware { use(ToolCallLimitMiddleware(maxToolCalls = 1)) }
        }
        assertFailsWith<LimitExceededException> { agent.invoke("Go") }
    }

    @Test
    fun `middleware can contribute tools`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Done."),
        )
        val weatherMiddleware = object : AgentMiddleware<Unit> {
            override val tools: List<Tool> = ToolsBuilder<Unit>().apply {
                readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" }
            }.build()
        }
        val agent = createAgent {
            model = fake
            middleware { use(weatherMiddleware) }
        }
        assertEquals("Done.", agent.invoke("Weather?").text)
    }

    @Test
    fun `a retry middleware registered directly replaces the built-in retry but a wrapped one adds to it`() = runTest {
        fun failingThenOk() = FakeModel.ofSteps(
            FakeStep.error(ProviderException(503, "unavailable")),
            FakeStep.error(ProviderException(503, "unavailable")),
            FakeStep.error(ProviderException(503, "unavailable")),
            FakeStep.reply("ok"),
        )
        val direct = failingThenOk()
        val replaced = createAgent {
            model = direct
            maxRetries = 1
            middleware { use(retryMiddleware(maxRetries = 1, initialBackoff = 1.milliseconds)) }
        }
        assertFailsWith<ProviderException> { replaced.invoke("go") }
        assertEquals(2, direct.requests.size)

        val inner = retryMiddleware<Unit>(maxRetries = 1, initialBackoff = 1.milliseconds)
        val wrapped = object : AgentMiddleware<Unit> {
            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse = inner.wrapModelCall(request, context, handler)
        }
        val nested = failingThenOk()
        val doubled = createAgent {
            model = nested
            maxRetries = 1
            middleware { use(wrapped) }
        }
        val result = doubled.invoke("go")
        assertEquals("ok", result.text)
        assertEquals(4, result.providerAttempts)
    }
}
