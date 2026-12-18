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
    fun `deny overrides await approval and allow`() {
        val decision = PolicyEvaluator.evaluate(
            listOf(
                PolicyDecision.Allow,
                PolicyDecision.AwaitApproval("wait"),
                PolicyDecision.Deny("no"),
            ),
        )
        assertEquals(PolicyDecision.Deny("no"), decision)
    }

    @Test
    fun `global policy denial blocks execute and middleware cannot bypass gate`() = runTest {
        var executed = 0
        var middlewareSawTool = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            policy("global-deny") { _, _ -> PolicyDecision.Deny("maintenance window") }
            tools {
                tool<AlphaInput>("work", "Work") {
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
    fun `awaiting approval is distinct from policy rejected`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            throwOnToolError = true
            policy("needs-approval") { _, _ ->
                PolicyDecision.AwaitApproval("manager sign-off")
            }
            tools {
                tool<AlphaInput>("work", "Work") { "ok" }
            }
        }
        val error = assertFailsWith<AwaitingApprovalException> { agent.invoke("go") }
        assertEquals("KAIT-E116", error.code)
        assertEquals(RunOutcome.AwaitingApproval, error.outcome)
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
                capability<CreateOrder>("purchase.create", "Create") {
                    authorization { _, _ -> false }
                    idempotencyKey { it.requestId }
                    execute { "created" }
                }
            }
        }
        val error = assertFailsWith<ToolAuthorizationException> { agent.invoke("go") }
        assertEquals(RunOutcome.PolicyRejected, error.outcome)
    }

    @Test
    fun `manifest lists declared policies`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            policy("global-deny") { _, _ -> PolicyDecision.Allow }
        }
        assertTrue(agent.manifestJson().contains("global-deny"))
    }

    private fun cachingAgent(
        executions: java.util.concurrent.atomic.AtomicInteger,
        cacheHits: java.util.concurrent.atomic.AtomicInteger,
        authorized: Boolean,
        policyDecision: PolicyDecision,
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
        policy("gate") { _, _ -> policyDecision }
        tools {
            capability<CreateOrder>("purchase.create", "Create") {
                authorization { _, _ -> authorized }
                idempotencyKey { it.requestId }
                execute {
                    executions.incrementAndGet()
                    "created"
                }
            }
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
        val agent = cachingAgent(executions, cacheHits, authorized = false, PolicyDecision.Allow)
        val result = agent.invoke("go")
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(0, executions.get())
        assertEquals(0, cacheHits.get())
        assertTrue(toolResult.isError)
        assertTrue("KAIT-E109" in toolResult.text, toolResult.text)
        assertTrue("cached" !in toolResult.text)
    }

    @Test
    fun `a caching middleware cannot return data for a tool denied by a policy`() = runTest {
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
        val agent = cachingAgent(executions, cacheHits, authorized = true, PolicyDecision.Deny("frozen"))
        val events = agent.stream("go").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(0, executions.get())
        assertEquals(0, cacheHits.get())
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue("KAIT-E115" in finished.result, finished.result)
        assertTrue("cached" !in finished.result)
    }

    @Test
    fun `a caching middleware still serves allowed calls without running the tool`() = runTest {
        val executions = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
        val agent = cachingAgent(executions, cacheHits, authorized = true, PolicyDecision.Allow)
        val result = agent.invoke("go")
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(0, executions.get())
        assertEquals(1, cacheHits.get())
        assertEquals("cached order data", toolResult.text)
    }
}
