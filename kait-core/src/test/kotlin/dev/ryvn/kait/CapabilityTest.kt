package dev.ryvn.kait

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
                "purchase.create",
                buildJsonObject {
                    put("storeId", "s1")
                    put("requestId", "req-1")
                },
            ),
            FakeStep.reply("done"),
        )
        throwOnToolError = throwOnError
        tools {
            capability<CreateOrder>("purchase.create", "Create a purchase order") {
                authorization { input, context -> context.canOrder && input.storeId == "s1" }
                approval = Approval.Required
                approve { input -> input.requestId.isNotBlank() }
                idempotencyKey { input -> input.requestId }
                execute { input ->
                    executed += input.requestId
                    "created ${input.requestId}"
                }
            }
        }
        middleware {
            wrapToolCall { request, handler ->
                seenKeys += request.idempotencyKey
                handler(request)
            }
        }
    }

    @Test
    fun `write capability without authorization fails registration with E203`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    capability<CreateOrder>("purchase.create", "Create") {
                        idempotencyKey { input -> input.requestId }
                        execute { input -> "created" }
                    }
                }
            }
        }
        assertEquals("KAIT-E203", error.code)
        assertTrue(error.message!!.contains("Add authorization"))
    }

    @Test
    fun `write capability without idempotency fails registration with E204`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    capability<CreateOrder>("purchase.create", "Create") {
                        authorization { input -> true }
                        execute { input -> "created" }
                    }
                }
            }
        }
        assertEquals("KAIT-E204", error.code)
        assertTrue(error.message!!.contains("idempotencyKey"))
    }

    @Test
    fun `approval required without handler fails registration with E206`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    capability<CreateOrder>("purchase.create", "Create") {
                        authorization { input -> true }
                        approval = Approval.Required
                        idempotencyKey { input -> input.requestId }
                        execute { input -> "created" }
                    }
                }
            }
        }
        assertEquals("KAIT-E206", error.code)
    }

    @Test
    fun `read capability and plain tool need no policies`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("ok"),
            )
            tools {
                tool<WeatherInput>("lookup", "Look up") { input -> "sunny ${input.city}" }
                capability<WeatherInput>("lookup_cap", "Look up") {
                    effect = ToolEffect.Read
                    execute { input -> "sunny ${input.city}" }
                }
            }
        }
        assertEquals("ok", agent.invoke("hi").text)
    }

    @Test
    fun `authorized write executes and middleware sees declared idempotency key`() = runTest {
        val executed = mutableListOf<String>()
        val seenKeys = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = true), executed, seenKeys = seenKeys)
        val result = agent.invoke("order", Caller(canOrder = true))
        assertEquals("done", result.text)
        assertEquals(listOf("req-1"), executed)
        assertEquals(listOf("req-1"), seenKeys)
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals("created req-1", toolResult.text)
        assertEquals(false, toolResult.isError)
    }

    @Test
    fun `denied authorization does not execute and model gets typed error`() = runTest {
        val executed = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = false), executed)
        val result = agent.invoke("order", Caller(canOrder = false))
        assertEquals(emptyList(), executed)
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(true, toolResult.isError)
        assertTrue(toolResult.text.contains("KAIT-E109"))
    }

    @Test
    fun `denied authorization throws typed exception when throwOnToolError`() = runTest {
        val executed = mutableListOf<String>()
        val agent = orderAgent(Caller(canOrder = false), executed, throwOnError = true)
        val error = assertFailsWith<ToolAuthorizationException> {
            agent.invoke("order", Caller(canOrder = false))
        }
        assertEquals("KAIT-E109", error.code)
        assertEquals(RunOutcome.AuthorizationDenied, error.outcome)
        assertEquals(emptyList(), executed)
    }
}
