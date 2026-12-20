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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class CreateOrder(val storeId: String, val requestId: String)

data class Caller(val canOrder: Boolean)

class CapabilityTest {
    private fun orderAgent(
        caller: Caller,
        executed: MutableList<String>,
        throwOnError: Boolean = false,
        seenKeys: MutableList<String> = mutableListOf(),
    ): Agent<Caller> = createAgent<Caller> {
        model = FakeModel.ofSteps(
            FakeStep.toolCall(
                "purchase_create",
                buildJsonObject {
                    put("storeId", "s1")
                    put("requestId", "req-1")
                },
            ),
            FakeStep.reply("done"),
        )
        throwOnToolError = throwOnError
        tools {
            writeTool<CreateOrder>("purchase_create", "Create a purchase order", allow = { input, context -> if ((context.canOrder && input.storeId == "s1") && (input.requestId.isNotBlank())) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { input, _, _ -> executed += input.requestId
                    "created ${input.requestId}" }
        }
        middleware {
            wrapToolCall { request, handler ->
                seenKeys += request.idempotencyKey
                handler(request)
            }
        }
    }

    @Test
    fun `read tools need no allow check`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("ok"),
            )
            tools {
                readTool<WeatherInput>("lookup", "Look up") { input -> "sunny ${input.city}" }
                readTool<WeatherInput>("lookup_cap", "Look up") { input -> "sunny ${input.city}" }
            }
        }
        assertEquals("ok", agent.invoke("hi").text)
    }

    @Test
    fun `authorized write executes and middleware sees declared idempotency key`() = runTest {
        val executed = mutableListOf<String>()
        val seenKeys = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = true), executed, seenKeys = seenKeys)
        val result = agent.invoke("order", context = Caller(canOrder = true))
        assertEquals("done", result.text)
        assertEquals(listOf("req-1"), executed)
        assertEquals(listOf("req-1"), seenKeys)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("created req-1", toolResult.text)
        assertEquals(false, toolResult.isError)
    }

    @Test
    fun `denied allow does not execute and model gets denial`() = runTest {
        val executed = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = false), executed)
        val result = agent.invoke("order", context = Caller(canOrder = false))
        assertEquals(emptyList(), executed)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(true, toolResult.isError)
        assertTrue(toolResult.text.contains("tool call denied"))
    }

    @Test
    fun `denied allow throws typed exception when throwOnToolError`() = runTest {
        val executed = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = false), executed, throwOnError = true)
        val error = assertFailsWith<ToolDeniedException> {
            agent.invoke("order", context = Caller(canOrder = false))
        }
        assertEquals("KAIT-E114", error.code)
        assertEquals(RunOutcome.Rejected, error.outcome)
        assertEquals(emptyList(), executed)
    }
}
