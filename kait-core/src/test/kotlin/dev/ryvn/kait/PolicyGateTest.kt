@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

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

class PolicyGateTest {
    @Test
    fun `restriction denial blocks execute and middleware cannot bypass gate`() = runTest {
        var executed = 0
        var middlewareSawTool = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            restrictTools("global-deny") { _, _ -> ToolDecision.Deny("maintenance window") }
            tools {
                readTool<AlphaInput>("work", "Work") {
                    executed++
                    "ok"
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    middlewareSawTool++
                    handler(request)
                }
            }
        }
        val events = agent.stream("go").toList()
        assertEquals(0, executed)
        assertEquals(0, middlewareSawTool)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(1, finished.size)
        assertEquals(ToolCallOutcome.Rejected, finished.single().outcome)
    }

    @Test
    fun `capability authorization denial outcome is policy rejected`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase.create",
                    buildJsonObject {
                        put("storeId", "s1")
                        put("requestId", "r1")
                    },
                ),
                FakeStep.reply("done"),
            )
            throwOnToolError = true
            tools {
                writeTool<CreateOrder>("purchase.create", "Create", allow = { input, context -> if ((false)) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { _ -> "created" }
            }
        }
        val error = assertFailsWith<ToolDeniedException> { agent.invoke("go") }
        assertEquals(RunOutcome.Rejected, error.outcome)
    }

    @Test
    fun `manifest lists declared restrictions`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            restrictTools("global-deny") { _, _ -> ToolDecision.Allow }
        }
        assertTrue(agent.manifestJson().contains("global-deny"))
    }

    private fun cachingAgent(
        executions: java.util.concurrent.atomic.AtomicInteger,
        cacheHits: java.util.concurrent.atomic.AtomicInteger,
        authorized: Boolean,
        decision: ToolDecision,
    ): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall(
                "purchase.create",
                buildJsonObject {
                    put("storeId", "s1")
                    put("requestId", "r1")
                },
            ),
            FakeStep.reply("done"),
        )
        restrictTools("gate") { _, _ -> decision }
        tools {
            writeTool<CreateOrder>("purchase.create", "Create", allow = { input, context -> if ((authorized)) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { _ -> executions.incrementAndGet()
                    "created" }
        }
        middleware {
            wrapToolCall { request, _ ->
                cacheHits.incrementAndGet()
                ToolResult(request.call.id, "cached order data")
            }
        }
    }

    @Test
    fun `a caching middleware cannot return data for a tool denied by its capability`() = runTest {
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
        val agent = cachingAgent(executions, cacheHits, authorized = false, ToolDecision.Allow)
        val result = agent.invoke("go")
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(0, executions.get())
        assertEquals(0, cacheHits.get())
        assertTrue(toolResult.isError)
        assertTrue("tool call denied" in toolResult.text, toolResult.text)
        assertTrue("cached" !in toolResult.text)
    }

    @Test
    fun `a caching middleware cannot return data for a tool denied by a restriction`() = runTest {
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
        val agent = cachingAgent(executions, cacheHits, authorized = true, ToolDecision.Deny("frozen"))
        val events = agent.stream("go").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(0, executions.get())
        assertEquals(0, cacheHits.get())
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue("tool call denied: frozen" in finished.result, finished.result)
        assertTrue("cached" !in finished.result)
    }

    @Test
    fun `a caching middleware still serves allowed calls without running the tool`() = runTest {
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
        val agent = cachingAgent(executions, cacheHits, authorized = true, ToolDecision.Allow)
        val result = agent.invoke("go")
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(0, executions.get())
        assertEquals(1, cacheHits.get())
        assertEquals("cached order data", toolResult.text)
    }
}
