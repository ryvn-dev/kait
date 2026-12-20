package dev.ryvn.kait.examples.streaming

import dev.ryvn.kait.Message
import dev.ryvn.kait.ktor.ChatResponse
import dev.ryvn.kait.ktor.ChatToolFinishedEvent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OrderAssistantTest {

    private data class SseEvent(val name: String, val data: String)

    private fun parseSse(body: String): List<SseEvent> = body.split("\n\n").mapNotNull { block ->
        val lines = block.lines()
        val name = lines.firstOrNull { it.startsWith("event: ") }?.removePrefix("event: ") ?: return@mapNotNull null
        SseEvent(name, lines.first { it.startsWith("data: ") }.removePrefix("data: "))
    }

    private fun orderCall(tool: String, orderId: String): FakeStep =
        FakeStep.toolCall(tool, buildJsonObject { put("orderId", orderId) })

    private suspend fun ApplicationTestBuilder.ask(
        path: String,
        user: String,
        password: String,
        message: String,
    ): HttpResponse = client.post(path) {
        contentType(ContentType.Application.Json)
        basicAuth(user, password)
        setBody("""{"message":"$message"}""")
    }

    @Test
    fun `order lookup streams tool events, tokens and completed`() = testApplication {
        val model = FakeModel.ofSteps(
            orderCall("lookup_order", "A-1001"),
            FakeStep.replyChunks("Order A-1001 ", "has shipped."),
        )
        application { orderModule(orderAgent(model, OrderStore())) }

        val response = ask("/assistant/stream", "bob", "builder", "Where is order A-1001?")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()!!.match(ContentType.Text.EventStream))
        val events = parseSse(response.bodyAsText())
        assertEquals(listOf("tool_started", "tool_finished", "token", "token", "completed"), events.map { it.name })
        val lookup = Json.decodeFromString<ChatToolFinishedEvent>(events[1].data)
        assertNull(lookup.result)
        assertFalse(lookup.isError)
        assertEquals("Order A-1001 has shipped.", Json.decodeFromString<ChatResponse>(events.last().data).text)
    }

    @Test
    fun `a customer cannot cancel an order`() = testApplication {
        val orders = OrderStore()
        val model = FakeModel.ofSteps(
            orderCall("cancel_order", "A-1001"),
            FakeStep.reply("Only an admin can cancel that order."),
        )
        application { orderModule(orderAgent(model, orders)) }

        val response = ask("/assistant/stream", "bob", "builder", "Cancel order A-1001")

        val events = parseSse(response.bodyAsText())
        val denial = Json.decodeFromString<ChatToolFinishedEvent>(events.single { it.name == "tool_finished" }.data)
        assertTrue(denial.isError)
        assertEquals("Rejected", denial.outcome)
        assertNull(denial.result)
        assertEquals("completed", events.last().name)
        assertEquals("shipped", orders.status("A-1001"))
        val seen = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue("only admins can cancel orders" in seen.text, seen.text)
    }

    @Test
    fun `an admin can cancel an order`() = testApplication {
        val orders = OrderStore()
        val model = FakeModel.ofSteps(
            orderCall("cancel_order", "A-1002"),
            FakeStep.reply("Order A-1002 is cancelled."),
        )
        application { orderModule(orderAgent(model, orders)) }

        val response = ask("/assistant", "alice", "wonderland", "Cancel order A-1002")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("cancelled", orders.status("A-1002"))
    }
}
