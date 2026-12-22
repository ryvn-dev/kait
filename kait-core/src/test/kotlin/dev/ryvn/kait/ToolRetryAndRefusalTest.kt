@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.toList
import kotlin.time.Duration.Companion.seconds

@Serializable
data class IdempotentOrder(val requestId: String)

data class TenantContext(val tenantId: String)

class ToolRetryAndRefusalTest {
    @Test
    fun `declared idempotency key reaches execute and is stable across reruns`() = runTest {
        val seenByExecute = mutableListOf<String>()
        val seenByMiddleware = mutableListOf<String>()
        fun agent() = createAgent<TenantContext> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject { put("requestId", "req-9") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<IdempotentOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, context -> "${context.tenantId}:${input.requestId}" }) { _, _, key -> seenByExecute += key
                        "created" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    seenByMiddleware += request.idempotencyKey
                    handler(request)
                }
            }
        }
        val first = agent().invoke("buy", context = TenantContext("t1"))
        val second = agent().invoke("buy", context = TenantContext("t1"))
        assertTrue(first.runId != second.runId)
        assertEquals(listOf("t1:req-9", "t1:req-9"), seenByExecute)
        assertEquals(seenByExecute, seenByMiddleware)
    }

    @Test
    fun `blank declared idempotency key is rejected at the gate`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject { put("requestId", "req-9") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<IdempotentOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> " " }) { _, _, _ -> executed++
                        "created" }
            }
        }
        val result = agent.invoke("buy")
        assertEquals(0, executed)
        assertTrue(
            result.messages.filterIsInstance<Message.ToolOutput>()
                .single().text.contains("KAIT-E118"),
        )
    }

    @Test
    fun `model refusal throws typed exception and never mixes into text`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                ModelResponse(
                    Message.Assistant(""),
                )
                    .withRefusal("I cannot help with that.")
            }
        }
        val error = assertFailsWith<ModelRefusalException> { agent.invoke("x") }
        assertEquals("KAIT-E117", error.code)
        assertEquals(RunOutcome.ModelRefusal, error.outcome)
        assertEquals("I cannot help with that.", error.refusal)
    }

    @Test
    fun `stream refusal emits no token and throws typed exception`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                ModelResponse(Message.Assistant("")).withRefusal("No.")
            }
        }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<ModelRefusalException> {
            agent.stream("x").toList(events)
        }
        assertEquals("No.", error.refusal)
        assertTrue(events.none { it is AgentEvent.Token })
        assertTrue(events.none { it is AgentEvent.Completed })
    }

    @Test
    fun `structured refusal does not trigger repair`() = runTest {
        var calls = 0
        val agent = createAgent {
            model = FakeModel {
                calls++
                ModelResponse(Message.Assistant("")).withRefusal("No.")
            }
        }
        assertFailsWith<ModelRefusalException> {
            agent.invoke<IdempotentOrder>("x")
        }
        assertEquals(1, calls)
    }

    @Test
    fun `read tool retry policy retries transient failures`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("requestId", "r1") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<IdempotentOrder>(
                    "lookup", "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3),
                ) {
                    attempts++
                    if (attempts < 3) throw IllegalStateException("flaky")
                    "found"
                }
            }
        }
        val result = agent.invoke("x")
        assertEquals(3, attempts)
        assertEquals("done", result.text)
    }

    @Test
    fun `write tool retry reuses the declared idempotency key`() = runTest {
        val keys = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject { put("requestId", "req-1") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<IdempotentOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> input.requestId }, retry = ToolRetryPolicy.Transient(maxAttempts = 2)) { _, _, key -> keys += key
                        if (keys.size < 2) throw ToolException("purchase_create", "not created yet")
                        "created" }
            }
        }
        agent.invoke("x")
        assertEquals(listOf("req-1", "req-1"), keys)
    }

    @Test
    fun `write retry with repeat NewWrite fails registration with E209`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    writeTool<IdempotentOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Allow }, retry = ToolRetryPolicy.Transient(maxAttempts = 2), repeat = WriteRepeat.NewWrite) { _, _, _ -> "created" }
                }
            }
        }
        assertEquals("KAIT-E209", error.code)
        assertTrue("idempotencyKey = { input, context -> ... }" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `tool without retry policy runs once`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("requestId", "r1") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<IdempotentOrder>("lookup", "Lookup") {
                    attempts++
                    throw IllegalStateException("down")
                }
            }
        }
        agent.invoke("x")
        assertEquals(1, attempts)
    }

    @Test
    fun `dynamic system prompt receives context and state and appends`() = runTest {
        val seen = mutableListOf<String>()
        val model = FakeModel { request ->
            seen += request.messages.filterIsInstance<Message.System>()
                .joinToString("|") { it.text }
            ModelResponse(Message.Assistant("ok"))
        }
        val agent = createAgent<TenantContext> {
            this.model = model
            systemPrompt = "Static."
            systemPrompt { context, state ->
                "Tenant ${context.tenantId} step ${state.step}."
            }
        }
        val result = agent.invoke("hi", context = TenantContext("t7"))
        assertEquals(listOf("Static.|Tenant t7 step 0."), seen)
        assertTrue(result.messages.none {
            it is Message.System && it.text.contains("Tenant")
        })
    }

    @Test
    fun `blank dynamic system prompt leaves request unchanged`() = runTest {
        var systems = listOf<String>()
        val agent = createAgent {
            model = FakeModel { request ->
                systems = request.messages.filterIsInstance<Message.System>()
                    .map { it.text }
                ModelResponse(Message.Assistant("ok"))
            }
            systemPrompt = "Static."
            systemPrompt { _, _ -> "  " }
        }
        agent.invoke("hi")
        assertEquals(listOf("Static."), systems)
    }
    @Test
    fun `tool call limit does not count gate rejected calls`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject { put("requestId", "bad") },
                ),
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject { put("requestId", "good") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<IdempotentOrder>("purchase_create", "Create", allow = { input, context -> if ((input.requestId == "good")) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { _, _, _ -> executed++
                        "created" }
            }
            middleware { use(toolCallLimitMiddleware(1)) }
        }
        val result = agent.invoke("x")
        assertEquals(1, executed)
        assertEquals("done", result.text)
    }

    @Test
    fun `manifest lists restrictions and middleware names are stable`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            tools {
                readTool<IdempotentOrder>("lookup", "Lookup") { "found" }
            }
            restrictTools("approval") { _, _ -> ToolDecision.Allow }
            middleware {
                beforeAgent { state -> state }
                wrapToolCall { request, handler -> handler(request) }
                beforeAgent { state -> state }
            }
        }
        val manifest = agent.manifestJson()
        assertTrue(manifest.contains("\"restrictions\""))
        assertTrue(manifest.contains("\"approval\""))
        assertTrue(manifest.contains("\"name\": \"beforeAgent\""))
        assertTrue(manifest.contains("\"name\": \"wrapToolCall\""))
        assertTrue(manifest.contains("\"name\": \"beforeAgent#2\""))
        assertTrue(!manifest.contains("\"custom\""))
    }

    private fun keyedWriteAgent(keys: MutableList<String>, failures: Int, failure: () -> Throwable) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("purchase_create", buildJsonObject { put("requestId", "req-7") }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        tools {
            writeTool<IdempotentOrder>(
                "purchase_create", "Create",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "order:${input.requestId}" },
                retry = ToolRetryPolicy.Transient(maxAttempts = 3),
            ) { _, _, key ->
                keys += key
                if (keys.size <= failures) throw failure()
                "created"
            }
        }
    }

    @Test
    fun `a keyed write under transient retry resends a network failure with the same key`() = runTest {
        val keys = mutableListOf<String>()
        val events = keyedWriteAgent(keys, failures = 1) { java.io.IOException("connection reset") }
            .stream("buy").toList()
        assertEquals(listOf("order:req-7", "order:req-7"), keys)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Completed, finished.outcome)
        assertEquals("created", finished.result)
    }

    @Test
    fun `a keyed write under transient retry resends a non fatal error with the same key`() = runTest {
        val keys = mutableListOf<String>()
        val events = keyedWriteAgent(keys, failures = 1) { AssertionError("client assertion") }
            .stream("buy").toList()
        assertEquals(listOf("order:req-7", "order:req-7"), keys)
        assertEquals(ToolCallOutcome.Completed, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
    }

    @Test
    fun `a keyed write that fails every attempt ends unknown with its key`() = runTest {
        val keys = mutableListOf<String>()
        val agent = keyedWriteAgent(keys, failures = 3) { java.io.IOException("connection reset") }
        val finished = agent.stream("buy").toList().filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(List(3) { "order:req-7" }, keys)
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertTrue("KAIT-E123" in finished.result, finished.result)
    }

    @Test
    fun `a NewWrite write runs once and ends unknown`() = runTest {
        var runs = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("purchase_create", buildJsonObject { put("requestId", "req-8") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<IdempotentOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    runs++
                    throw java.io.IOException("connection reset")
                }
            }
        }
        val finished = agent.stream("buy").toList().filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(1, runs)
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
    }

    @Serializable
    data class CheckedOrder(val requestId: String) {
        init {
            require(requestId.startsWith("req-")) { "requestId must start with req-" }
        }
    }

    @Test
    fun `argument decode errors are not retried and cost no backoff`() = runTest {
        var handlerRuns = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("other", "x") }),
                FakeStep.toolCall("checked", buildJsonObject { put("requestId", "bad") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<IdempotentOrder>("lookup", "Lookup", retry = ToolRetryPolicy.Transient(5, 1.seconds)) {
                    handlerRuns++
                    "found"
                }
                readTool<CheckedOrder>("checked", "Checked", retry = ToolRetryPolicy.Transient(5, 1.seconds)) {
                    handlerRuns++
                    "found"
                }
            }
        }
        val start = testScheduler.currentTime
        val outputs = agent.invoke("x").messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(0, handlerRuns)
        assertEquals(0L, testScheduler.currentTime - start)
        assertEquals(2, outputs.size)
        assertTrue(outputs.all { it.isError && "Could not parse arguments" in it.text }, outputs.toString())
    }

    @Test
    fun `tool retry backoff doubles from the first wait with equal jitter`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("requestId", "r1") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<IdempotentOrder>("lookup", "Lookup", retry = ToolRetryPolicy.Transient(4, 1.seconds)) {
                    attempts++
                    throw IllegalStateException("down")
                }
            }
        }
        val start = testScheduler.currentTime
        agent.invoke("x")
        assertEquals(4, attempts)
        val waited = testScheduler.currentTime - start
        assertTrue(waited in 3_500L..7_000L, "waited $waited ms for windows of 1 s, 2 s and 4 s")
    }

    @Test
    fun `a call refused by the tool call limit is rejected, not failed`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("requestId", "a") }),
                FakeStep.toolCall("lookup", buildJsonObject { put("requestId", "b") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<IdempotentOrder>("lookup", "Lookup") {
                    executed++
                    "found"
                }
            }
            middleware { use(toolCallLimitMiddleware(1)) }
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<LimitExceededException> { agent.stream("x").toList(events) }
        assertEquals(1, executed)
        assertEquals(
            listOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected),
            events.filterIsInstance<AgentEvent.ToolFinished>().map { it.outcome },
        )
    }
}
