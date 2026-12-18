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
}
