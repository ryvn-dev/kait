@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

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

@Serializable
data class DropCOrder(val requestId: String)

data class DropCTenant(val tenantId: String)

class DropCTest {
    @Test
    fun `declared idempotency key reaches execute and is stable across reruns`() = runTest {
        val seenByExecute = mutableListOf<String>()
        val seenByMiddleware = mutableListOf<String>()
        fun agent() = createAgent<DropCTenant> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase.create",
                    buildJsonObject { put("requestId", "req-9") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                capability<DropCOrder>("purchase.create", "Create") {
                    authorization { _, _ -> true }
                    idempotencyKey { input, context ->
                        "${context.tenantId}:${input.requestId}"
                    }
                    execute { _, _, key ->
                        seenByExecute += key
                        "created"
                    }
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    seenByMiddleware += request.idempotencyKey
                    handler(request)
                }
            }
        }
        val first = agent().invoke("buy", DropCTenant("t1"))
        val second = agent().invoke("buy", DropCTenant("t1"))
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
                    "purchase.create",
                    buildJsonObject { put("requestId", "req-9") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                capability<DropCOrder>("purchase.create", "Create") {
                    authorization { true }
                    idempotencyKey { " " }
                    execute {
                        executed++
                        "created"
                    }
                }
            }
        }
        val result = agent.invoke("buy")
        assertEquals(0, executed)
        assertTrue(
            result.messages.filterIsInstance<Message.ToolResult>()
                .single().text.contains("KAIT-E118"),
        )
    }

    @Test
    fun `model refusal throws typed exception and never mixes into text`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                ModelResponse(
                    Message.Assistant(""),
                    refusal = "I cannot help with that.",
                )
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
                ModelResponse(Message.Assistant(""), refusal = "No.")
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
                ModelResponse(Message.Assistant(""), refusal = "No.")
            }
        }
        assertFailsWith<ModelRefusalException> {
            agent.invoke<DropCOrder>("x")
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
                tool<DropCOrder>(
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
    fun `write capability retry reuses the declared idempotency key`() = runTest {
        val keys = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase.create",
                    buildJsonObject { put("requestId", "req-1") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                capability<DropCOrder>("purchase.create", "Create") {
                    authorization { true }
                    idempotencyKey { input -> input.requestId }
                    retry = ToolRetryPolicy.Transient(maxAttempts = 2)
                    execute { _, _, key ->
                        keys += key
                        if (keys.size < 2) throw IllegalStateException("lost response")
                        "created"
                    }
                }
            }
        }
        agent.invoke("x")
        assertEquals(listOf("req-1", "req-1"), keys)
    }

    @Test
    fun `write retry without idempotency key fails registration with E209`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    capability<DropCOrder>("purchase.create", "Create") {
                        authorization { true }
                        retry = ToolRetryPolicy.Transient(maxAttempts = 2)
                        execute { "created" }
                    }
                }
            }
        }
        assertEquals("KAIT-E209", error.code)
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
                tool<DropCOrder>("lookup", "Lookup") {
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
        val agent = createAgent<DropCTenant> {
            this.model = model
            systemPrompt = "Static."
            systemPrompt { context, state ->
                "Tenant ${context.tenantId} step ${state.step}."
            }
        }
        val result = agent.invoke("hi", DropCTenant("t7"))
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
                    "purchase.create",
                    buildJsonObject { put("requestId", "bad") },
                ),
                FakeStep.toolCall(
                    "purchase.create",
                    buildJsonObject { put("requestId", "good") },
                ),
                FakeStep.reply("done"),
            )
            tools {
                capability<DropCOrder>("purchase.create", "Create") {
                    authorization { input -> input.requestId == "good" }
                    idempotencyKey { input -> input.requestId }
                    execute {
                        executed++
                        "created"
                    }
                }
            }
            middleware { use(toolCallLimitMiddleware(1)) }
        }
        val result = agent.invoke("x")
        assertEquals(1, executed)
        assertEquals("done", result.text)
    }

    @Test
    fun `manifest approval ignores unrelated gate policies and middleware names are stable`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            tools {
                tool<DropCOrder>("lookup", "Lookup") { "found" }
            }
            restrictTools("approval") { _, _ -> ToolDecision.Allow }
            middleware {
                beforeAgent { state -> state }
                wrapToolCall { request, handler -> handler(request) }
                beforeAgent { state -> state }
            }
        }
        val manifest = agent.manifestJson()
        assertTrue(manifest.contains("\"approval\": \"not_required\""))
        assertTrue(manifest.contains("\"gatePolicies\""))
        assertTrue(manifest.contains("\"approval\""))
        assertTrue(manifest.contains("\"name\": \"beforeAgent\""))
        assertTrue(manifest.contains("\"name\": \"wrapToolCall\""))
        assertTrue(manifest.contains("\"name\": \"beforeAgent#2\""))
        assertTrue(!manifest.contains("\"custom\""))
    }}
