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

@Serializable
private data class OrderCityInput(val city: String)

class MiddlewareOrderTest {

    private fun recording(name: String, events: MutableList<String>): AgentMiddleware<Unit> =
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
    fun `three middleware before hooks in list order after hooks reversed wrap nested`() = runTest {
        val events = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Done."),
            )
            tools { readTool<OrderCityInput>("lookup", "Lookup") { "Sunny" } }
            middleware {
                use(recording("A", events))
                use(recording("B", events))
                use(recording("C", events))
            }
        }
        agent.invoke("Weather?")
        assertEquals(
            listOf(
                "A.beforeAgent", "B.beforeAgent", "C.beforeAgent",
                "A.beforeModel", "B.beforeModel", "C.beforeModel",
                "A.wrapModelCall.in", "B.wrapModelCall.in", "C.wrapModelCall.in",
                "C.wrapModelCall.out", "B.wrapModelCall.out", "A.wrapModelCall.out",
                "C.afterModel", "B.afterModel", "A.afterModel",
                "A.wrapToolCall.in", "B.wrapToolCall.in", "C.wrapToolCall.in",
                "C.wrapToolCall.out", "B.wrapToolCall.out", "A.wrapToolCall.out",
                "A.beforeModel", "B.beforeModel", "C.beforeModel",
                "A.wrapModelCall.in", "B.wrapModelCall.in", "C.wrapModelCall.in",
                "C.wrapModelCall.out", "B.wrapModelCall.out", "A.wrapModelCall.out",
                "C.afterModel", "B.afterModel", "A.afterModel",
                "C.afterAgent", "B.afterAgent", "A.afterAgent",
            ),
            events,
        )
    }

    @Test
    fun `dsl lambda hooks keep registration order between use calls`() = runTest {
        val events = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted("Hi.")
            middleware {
                use(recording("A", events))
                beforeAgent { state -> events += "lambda.beforeAgent"; state }
                afterAgent { state -> events += "lambda.afterAgent"; state }
                use(recording("B", events))
            }
        }
        agent.invoke("Hi")
        assertEquals(
            listOf(
                "A.beforeAgent", "lambda.beforeAgent", "B.beforeAgent",
                "A.beforeModel", "B.beforeModel",
                "A.wrapModelCall.in", "B.wrapModelCall.in",
                "B.wrapModelCall.out", "A.wrapModelCall.out",
                "B.afterModel", "A.afterModel",
                "B.afterAgent", "lambda.afterAgent", "A.afterAgent",
            ),
            events,
        )
    }

    @Test
    fun `wrapToolCall that never calls handler keeps inner middleware and tool unrun`() = runTest {
        val events = mutableListOf<String>()
        var toolRuns = 0
        val blocker = object : AgentMiddleware<Unit> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult {
                events += "blocker.wrapToolCall"
                return ToolResult(request.call.id, "blocked", isError = true)
            }
        }
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<OrderCityInput>("lookup", "Lookup") {
                    toolRuns++
                    "Sunny"
                }
            }
            middleware {
                use(blocker)
                use(recording("inner", events))
            }
        }
        agent.invoke("Weather?")
        assertEquals(0, toolRuns)
        assertEquals(
            listOf(
                "inner.beforeAgent", "inner.beforeModel",
                "inner.wrapModelCall.in", "inner.wrapModelCall.out", "inner.afterModel",
                "blocker.wrapToolCall",
                "inner.beforeModel",
                "inner.wrapModelCall.in", "inner.wrapModelCall.out", "inner.afterModel",
                "inner.afterAgent",
            ),
            events,
        )
        val toolOutput = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("blocked", toolOutput.text)
        assertEquals(true, toolOutput.isError)
    }
}
