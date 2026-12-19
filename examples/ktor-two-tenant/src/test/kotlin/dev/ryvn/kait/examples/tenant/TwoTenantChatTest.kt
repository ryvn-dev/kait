package dev.ryvn.kait.examples.tenant

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class TwoTenantChatTest {

    private fun lookup(orderId: String) =
        FakeStep.toolCall("lookup_order", buildJsonObject { put("orderId", orderId) })

    @Test
    fun `same user name and conversation id keep separate histories per tenant`() {
        val echoHistory = FakeModel { request ->
            val said = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
            ModelResponse(Message.Assistant(said))
        }
        twoTenantTest(echoHistory) {
            chatText(TenantUser.acmeAlice, "acme-secret")
            val globex = chatText(TenantUser.globexAlice, "globex-hello")
            val acme = chatText(TenantUser.acmeAlice, "acme-again")

            assertDoesNotSee(globex, "acme-secret")
            assertSees(acme, "acme-secret|acme-again")
        }
    }

    @Test
    fun `a crafted conversation id cannot reach another tenant history`() {
        val echoHistory = FakeModel { request ->
            val said = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
            ModelResponse(Message.Assistant(said))
        }
        twoTenantTest(echoHistory) {
            chatText(TenantUser.acmeAlice, "acme-secret", conversationId = "shared")
            val spoofed = chatText(
                TenantUser.globexAlice, "globex-hello",
                conversationId = "acme:alice:shared",
            )

            assertDoesNotSee(spoofed, "acme-secret")
        }
    }

    @Test
    fun `the same order id resolves inside the caller tenant only`() {
        val model = FakeModel.ofSteps(
            lookup("order-1"),
            FakeStep.reply("Acme order-1: 10 keyboards, shipped"),
            lookup("order-1"),
            FakeStep.reply("Globex order-1: 3 monitors, delivered"),
        )
        val orders = Orders()
        twoTenantTest(model, orders) {
            val acme = chatText(TenantUser.acmeAlice, "Where is order-1?")
            val globex = chatText(TenantUser.globexAlice, "Where is order-1?")

            assertSees(acme, "10 keyboards")
            assertDoesNotSee(acme, "3 monitors")
            assertSees(globex, "3 monitors")
            assertDoesNotSee(globex, "10 keyboards")
            assertEquals(2, orders.executedLookups)
            val toolResults = model.requests.flatMap { it.messages }
                .filterIsInstance<Message.ToolResult>().map { it.text }
            assertEquals(
                listOf("Acme order-1: 10 keyboards, shipped", "Globex order-1: 3 monitors, delivered"),
                toolResults,
            )
        }
    }

    @Test
    fun `an order from another tenant is denied and never looked up`() {
        val model = FakeModel.ofSteps(
            lookup("order-acme-only"),
            FakeStep.reply("I could not find that order in your tenant."),
        )
        val orders = Orders()
        twoTenantTest(model, orders) {
            val globex = chatText(TenantUser.globexCarol, "Where is order-acme-only?")

            assertDoesNotSee(globex, "standing desk")
            assertEquals(0, orders.executedLookups)
            val toolResult = model.requests[1].messages
                .filterIsInstance<Message.ToolResult>().single()
            assertEquals(true, toolResult.isError)
            assertDoesNotSee(toolResult.text, "standing desk")
        }
    }

    @Test
    fun `wrong password and unknown tenant are rejected before the agent runs`() {
        val model = FakeModel.scripted("never sent")
        twoTenantTest(model) {
            assertUnauthorized(TenantUser("alice@acme", "globex-alice"))
            assertUnauthorized(TenantUser("alice@initech", "acme-alice"))
            assertUnauthorized(TenantUser("alice", "acme-alice"))
        }
        assertEquals(0, model.requests.size)
    }
}
