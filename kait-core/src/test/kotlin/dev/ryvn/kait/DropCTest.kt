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
                .single().text.contains("KAIT-E208"),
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
}
