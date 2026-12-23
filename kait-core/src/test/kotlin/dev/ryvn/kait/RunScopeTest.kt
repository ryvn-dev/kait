@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ModelCallLimitMiddleware
import dev.ryvn.kait.core.ToolCallLimitMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class ScopeInput(val id: String)

class RunScopeTest {
    @Test fun `managed model and tool share gate and usage`() = runTest {
        var executions = 0
        val agent = createAgent {
            model = FakeModel.scripted("plan")
            tools {
                writeTool<ScopeInput>(
                    "write", "write",
                    allow = { _, _ -> ToolDecision.Deny("no") },
                    repeat = WriteRepeat.NewWrite,
                ) { _, _, _ ->
                    executions++
                    "done"
                }
            }
        }
        agent.runScope {
            assertEquals("plan", model.ask("plan").message.text)
            assertTrue(usage.totalTokens > 0)
            val denied = tools.call(ToolCall("w1", "write", buildJsonObject { put("id", "1") }), step = 1, index = 0)
            assertEquals(ToolCallOutcome.Rejected, denied.outcome)
        }
        assertEquals(0, executions)
    }

    @Test fun `scope tool port refuses a tool the model request at that step did not offer`() = runTest {
        var charges = 0
        var lookups = 0
        val rejected = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted("plan")
            tools {
                readTool<ScopeInput>("lookup", "lookup") {
                    lookups++
                    "found"
                }
                writeTool<ScopeInput>("charge", "charge", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    charges++
                    "charged"
                }
            }
            middleware {
                use(object : AgentMiddleware<Unit> {
                    override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: Unit) {
                        rejected += request.name
                    }
                })
            }
        }
        agent.runScope {
            val lookup = tools.tools.filter { it.name == "lookup" }
            model.complete(ModelPortRequest(listOf(Message.User("plan"))).withTools(lookup))
            val refused = tools.call(ToolCall("c1", "charge", buildJsonObject { put("id", "1") }), step = 0, index = 0)
            assertEquals(ToolCallOutcome.Rejected, refused.outcome)
            assertTrue(refused.isError)
            assertTrue("was not offered" in refused.text, refused.text)
            val offered = tools.call(ToolCall("c2", "lookup", buildJsonObject { put("id", "1") }), step = 0, index = 1)
            assertEquals(ToolCallOutcome.Completed, offered.outcome)
        }
        assertEquals(0, charges)
        assertEquals(1, lookups)
        assertEquals(listOf("charge"), rejected)
    }

    @Test fun `child scope has new id and shared usage`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        agent.runScope {
            val parent = runId
            model.ask("x")
            childScope {
                assertNotEquals(parent, runId)
                assertTrue(usage.totalTokens > 0)
            }
        }
    }

    @Test fun `deadline bounds scope work`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        assertFailsWith<KaitTimeoutException> {
            agent.runScope {
                withDeadline(10.milliseconds) { delay(1_000) }
            }
        }
    }

    @Test fun `null result is not reported as a timeout`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        val scoped: String? = agent.runScope { null }
        assertEquals(null, scoped)
        val bounded: String? = agent.runScope {
            withDeadline(1_000.milliseconds) { null }
        }
        assertEquals(null, bounded)
    }

    @Test fun `child scope shares the provider attempt cap`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("x", "y")
            maxProviderAttempts = 1
            maxRetries = 0
        }
        var root = ""
        val stopped = assertFailsWith<LimitExceededException> {
            agent.runScope {
                root = runId
                model.ask("x")
                childScope { model.ask("y") }
            }
        }
        assertTrue(stopped.message!!.startsWith("KAIT-E102: Run '$root' reached its limit of 1 provider attempts "), stopped.message)
    }

    @Test fun `parallel managed model calls get distinct steps`() = runTest {
        val steps = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val agent = createAgent {
            model = FakeModel { request ->
                steps += request.step
                ModelResponse(Message.Assistant("x"), Usage(1, 1))
            }
        }
        agent.runScope {
            coroutineScope {
                (1..16).map { async { model.ask("x") } }.awaitAll()
            }
        }
        assertEquals((0..15).toSet(), steps)
    }
    @Test fun `scope tool port returns error results even when the agent throws on tool errors`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted()
            throwOnToolError = true
            tools {
                writeTool<ScopeInput>("locked", "locked", allow = { _, _ -> ToolDecision.Deny("locked") }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "done" }
                readTool<ScopeInput>("lookup", "lookup") { throw IllegalStateException("lookup down") }
                writeTool<ScopeInput>("charge", "charge", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    throw java.io.IOException("connection reset")
                }
            }
        }
        val args = buildJsonObject { put("id", "1") }
        agent.runScope {
            assertEquals(ToolCallOutcome.Rejected, tools.call(ToolCall("l1", "locked", args), step = 0, index = 0).outcome)
            val failed = tools.call(ToolCall("r1", "lookup", args), step = 0, index = 1)
            assertEquals(ToolCallOutcome.Failed, failed.outcome)
            assertTrue(failed.isError && "Tool 'lookup' failed" in failed.text && "lookup down" !in failed.text, failed.text)
            assertEquals(ToolCallOutcome.Unknown, tools.call(ToolCall("c1", "charge", args), step = 0, index = 2).outcome)
        }
    }

    @Test fun `reusing an operation id for a different call is a configuration error`() = runTest {
        val keys = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted()
            tools {
                writeTool<ScopeInput>("charge", "charge", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { input, _, key ->
                    keys += key
                    "charged ${input.id}"
                }
                writeTool<ScopeInput>("refund", "refund", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "refunded" }
            }
        }
        val a = buildJsonObject { put("id", "a") }
        val b = buildJsonObject { put("id", "b") }
        var scopeRunId = ""
        agent.runScope {
            scopeRunId = runId
            tools.call(ToolCall("c1", "charge", a), step = 0, index = 0)
            tools.call(ToolCall("c1-again", "charge", a), step = 0, index = 0)
            val otherArguments = assertFailsWith<KaitConfigurationException> {
                tools.call(ToolCall("c2", "charge", b), step = 0, index = 0)
            }
            assertEquals("KAIT-E215", otherArguments.code)
            val otherTool = assertFailsWith<KaitConfigurationException> {
                tools.call(ToolCall("r1", "refund", a), step = 0, index = 0)
            }
            assertEquals("KAIT-E215", otherTool.code)
            tools.call(ToolCall("c3", "charge", b), step = 0, index = 1)
        }
        assertEquals(listOf("$scopeRunId:0:0", "$scopeRunId:0:0", "$scopeRunId:0:1"), keys)
    }

    @Test fun `child scopes label calls with their own run id but key them by the root scope's operation ids`() = runTest {
        val seen = mutableListOf<List<String>>()
        var executions = 0
        val agent = createAgent {
            model = FakeModel.scripted()
            tools {
                writeTool<ScopeInput>("charge", "charge", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { input, _, key ->
                    executions++
                    "charged ${input.id} under $key"
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    seen += listOf(request.runId, request.operationId, request.idempotencyKey)
                    handler(request)
                }
            }
        }
        val a = buildJsonObject { put("id", "a") }
        val b = buildJsonObject { put("id", "b") }
        agent.runScope {
            val root = runId
            val first = childScope { runId.also { tools.call(ToolCall("c1", "charge", a), step = 0, index = 0) } }
            val second = childScope { runId.also { tools.call(ToolCall("c2", "charge", a), step = 0, index = 0) } }
            assertNotEquals(root, first)
            assertNotEquals(root, second)
            assertNotEquals(first, second)
            val otherArguments = assertFailsWith<KaitConfigurationException> {
                childScope { tools.call(ToolCall("c3", "charge", b), step = 0, index = 0) }
            }
            assertEquals("KAIT-E215", otherArguments.code)
            assertEquals(
                listOf(listOf(first, "$root:0:0", "$root:0:0"), listOf(second, "$root:0:0", "$root:0:0")),
                seen,
            )
        }
        assertEquals(2, executions)
    }

    @Test fun `two call limit instances never share a per run counter`() = runTest {
        fun <T : Any> twins(create: () -> T): Pair<T, T> {
            val byHash = HashMap<Int, T>()
            repeat(5_000_000) {
                val next = create()
                val earlier = byHash.putIfAbsent(System.identityHashCode(next), next)
                if (earlier != null) return earlier to next
            }
            error("no identity hash collision found")
        }
        val (toolLimitA, toolLimitB) = twins { ToolCallLimitMiddleware<Unit>(1) }
        val (modelLimitA, modelLimitB) = twins { ModelCallLimitMiddleware<Unit>(1) }
        val tool = ToolsBuilder<Any?>().apply { readTool<ScopeInput>("lookup", "lookup") { "found" } }.build().single()
        val toolRequest = ToolCallRequest(ToolCall("c1", "lookup", buildJsonObject { put("id", "1") }), tool)
        val fake = FakeModel.scripted()
        val modelRequest = ModelRequest(fake, listOf(Message.User("x")))
        val agent = createAgent { model = fake }
        agent.runScope {
            for (limit in listOf(toolLimitA, toolLimitB)) {
                limit.wrapToolCall(toolRequest, Unit) { ToolResult(it.call.id, "ok") }
            }
            for (limit in listOf(modelLimitA, modelLimitB)) {
                limit.wrapModelCall(modelRequest, Unit) { ModelResponse(Message.Assistant("ok")) }
            }
        }
    }
}
