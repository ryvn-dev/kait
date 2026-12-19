package dev.ryvn.kait.ktor

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class HotelBooking(val hotelId: String)

private data class ConfirmedIntent(val intentId: String)

private fun missingRuntime(piece: String) {
    throw AssertionError("Not expressible yet: $piece. Write this step against the new API, then remove this call and the @Ignore.")
}

class RunObservationTest {

    @Test
    @Ignore("Runs cannot be started once and observed by id yet; every stream request starts a new execution.")
    fun `two frontends observing one managed run see one execution and book once`() {
        // Given a booking run started once through the runtime for intent-1, returning a run id.
        // When two frontends subscribe to that run id over SSE, and one of them disconnects and re-subscribes.
        // Then all subscriptions receive the same events for the same run id, in order,
        //   no subscription starts a new execution, the model is called once per step,
        //   and create_booking executes once.
        val executions = AtomicInteger()
        missingRuntime("start() and observe(runId) behind the SSE route")
        assertEquals(1, executions.get())
    }

    @Test
    fun `current behaviour - a second stream request re-runs the turn and only the caller key prevents a second booking`() = testApplication {
        val executions = AtomicInteger()
        val bookings = ConcurrentHashMap<String, String>()
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolResult }) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_1", "create_booking", buildJsonObject { put("hotelId", "hotel-1") }))),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Booked."), Usage(1, 1), FinishReason.Stop)
            }
        }
        val agent = createAgent<ConfirmedIntent> {
            this.model = model
            retries = 0
            tools {
                writeTool<HotelBooking>(
                    "create_booking",
                    "Create a booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, intent -> intent.intentId },
                ) { input, _, key ->
                    executions.incrementAndGet()
                    bookings.computeIfAbsent(key) { "booking for ${input.hotelId}" }
                }
            }
        }
        application {
            install(Kait) {
                agentWithContext(agent) { call -> ConfirmedIntent(call.request.headers["X-Intent"] ?: "missing") }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }

        repeat(2) {
            val body = client.post("/chat/stream") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                header("X-Intent", "intent-1")
                setBody("""{"message":"Book hotel-1.","conversationId":"c1"}""")
            }.bodyAsText()
            assertTrue(body.contains("event: completed"), body)
        }

        assertEquals(4, model.requests.size)
        assertEquals(2, executions.get())
        assertEquals(1, bookings.size)
    }
}
