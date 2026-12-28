@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class Room(val hotelId: String, val nights: Int)

private class Guest(val user: String)

/**
 * A booking agent whose next model calls fail as [rateLimits] and [stalls] say: a rate limit for each of the next
 * [rateLimits] calls, or a call that outlasts the run's timeout for each of the next [stalls]; and whose next
 * [toolTimeouts] tool calls fail the run with a tool timeout before their handler runs. A booking waits in [during] and
 * holds a lease of [lease].
 */
private class FlakyDesk(runTimeout: Duration? = 2.minutes, lease: Duration? = null) {
    @Volatile
    var during: suspend () -> Unit = {}
    val bookings = CopyOnWriteArrayList<String>()
    val rateLimits = AtomicInteger()
    val stalls = AtomicInteger()
    val toolTimeouts = AtomicInteger()
    val store = InMemoryExecutionStore()
    private val timeouts = object : AgentMiddleware<Guest> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Guest,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult {
            if (toolTimeouts.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) throw ToolTimeoutException(request.name, 5.seconds)
            return handler(request)
        }
    }
    val agent: Agent<Guest> = createAgent<Guest> {
        model = FakeModel { request ->
            if (rateLimits.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) throw RateLimitException()
            if (stalls.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) delay(30.seconds)
            val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (output == null) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_1", "book_room", buildJsonObject { put("hotelId", "hotel-1"); put("nights", 2) }))),
                    Usage(3, 2),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Result: ${output.text}"), Usage(2, 1), FinishReason.Stop)
            }
        }
        maxRetries = 0
        timeout = runTimeout
        executionStore = store
        middleware { use(timeouts) }
        tools {
            writeTool<Room>(
                "book_room",
                "Book a room",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, guest -> "book:${guest.user}:${input.hotelId}" },
                approval = requireApproval(
                    principal = { _, guest -> guest.user },
                    tenant = { _, _ -> "demo" },
                    domainVersion = { _, _ -> "rooms@1" },
                    approvers = { approval, by -> by == approval.binding.principal },
                    expiresIn = 30.minutes,
                    lease = lease,
                ),
            ) { input, _, _ ->
                during()
                bookings += input.hotelId
                "booked ${input.hotelId} for ${input.nights} nights"
            }
        }
    }
}

private fun ApplicationTestBuilder.serve(desk: FlakyDesk) {
    application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            heartbeatInterval = null
        }
        routing { kaitTurns(desk.agent, context = { call -> Guest(call.request.headers["X-User"] ?: "nobody") }) }
    }
}

private suspend fun HttpClient.send(path: String, body: String? = null): HttpResponse =
    post(path) {
        header("X-User", "alice")
        contentType(ContentType.Application.Json)
        if (body != null) setBody(body)
    }

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.error(): JsonObject = getValue("error").jsonObject

private fun JsonObject.retryable(): Boolean = getValue("retryable").jsonPrimitive.boolean

/** The data of the terminal `error` event of an SSE body. */
private fun sseError(body: String): JsonObject =
    Json.parseToJsonElement(body.substringAfter("event: error\ndata: ").substringBefore("\n")).jsonObject.error()

/** Starts turn [runId], which pauses for its booking, and approves the booking; nothing is booked yet. */
private suspend fun HttpClient.pausedAndApproved(runId: String) {
    val started = send("/turns/$runId", """{"message":"Book hotel-1 for two nights."}""")
    assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
    val approvalId = started.json().getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
    val decided = send("/turns/$runId/decisions", """{"approvalId":"$approvalId","decision":"approve"}""")
    assertEquals(HttpStatusCode.OK, decided.status, decided.bodyAsText())
}

/** The answer to a resume of trip-1 while another request is inside its booking, which then ends. */
private suspend fun HttpClient.resumeDuringTheWrite(desk: FlakyDesk, path: String = "/turns/trip-1/resume"): HttpResponse = coroutineScope {
    pausedAndApproved("trip-1")
    val writing = CompletableDeferred<Unit>()
    val answered = CompletableDeferred<Unit>()
    desk.during = {
        writing.complete(Unit)
        answered.await()
    }
    val first = async { send("/turns/trip-1/resume") }
    writing.await()
    val second = send(path)
    answered.complete(Unit)
    assertEquals(HttpStatusCode.OK, first.await().status)
    assertEquals(listOf("hotel-1"), desk.bookings)
    second
}

class TurnRoutesRetryableTest {
    @Test
    fun `a turn at work in another request is 409 step_running with the seconds left of its run lease in Retry-After`() = testApplication {
        val desk = FlakyDesk(lease = 20.seconds)
        serve(desk)

        val refused = client.resumeDuringTheWrite(desk)

        val error = refused.json().error()
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("step_running", error.text("type"))
        assertTrue(error.retryable(), error.toString())
        assertEquals(setOf("type", "message", "retryable", "code", "runId"), error.keys)
        val wait = refused.headers[HttpHeaders.RetryAfter]?.toInt()
        assertTrue(wait in 21..30, "Retry-After was $wait: the run's lease lasts 30 seconds, whatever the write's own is")
    }

    @Test
    fun `a turn at work in a write with the default lease asks for at most 30 seconds`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)

        val refused = client.resumeDuringTheWrite(desk)

        assertTrue(refused.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..30, refused.headers.toString())
    }

    @Test
    fun `the stream form answers step_running in its error event and has no Retry-After header`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)

        val refused = client.resumeDuringTheWrite(desk, "/turns/trip-1/resume/stream")

        assertEquals("step_running", sseError(refused.bodyAsText()).text("type"))
        assertNull(refused.headers[HttpHeaders.RetryAfter])
    }

    @Test
    fun `Retry-After of a running write is the lease's rest rounded up, 1 to 60, and absent without a lease end or a retry`() {
        val now = Instant.parse("2027-01-01T00:00:00Z")
        fun wait(leaseUntil: Instant?, reason: ExecutionConflictReason = ExecutionConflictReason.StepRunning, afterWrite: Boolean = false): String? {
            val failure = ExecutionConflictException("r1", reason, null, null, StepKey("book", 1), null, startedHere = false, leaseUntil)
            val (status, body) = turnHttpError(failure, afterWrite)
            return retryAfterOf(failure, status, body, now)
        }

        assertEquals("12", wait(now.plusMillis(11_001)))
        assertEquals("11", wait(now.plusSeconds(11)))
        assertEquals("1", wait(now))
        assertEquals("1", wait(now.minusSeconds(90)))
        assertEquals("60", wait(now.plusSeconds(7200)))
        assertNull(wait(null))
        assertNull(wait(now.plusSeconds(11), afterWrite = true))
        assertNull(wait(now.plusSeconds(11), ExecutionConflictReason.StepOutcomeUnknown))
    }

    @Test
    fun `a rate limit on start before any write keeps the turn, says to resume and is not retryable for start`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)
        desk.rateLimits.set(1)

        val started = client.send("/turns/trip-1", """{"message":"Book hotel-1 for two nights."}""")
        val error = started.json().error()
        assertEquals(HttpStatusCode.TooManyRequests, started.status)
        assertEquals("rate_limited", error.text("type"))
        assertFalse(error.retryable(), error.toString())
        assertTrue("resume" in error.text("message"), error.text("message"))

        val again = client.send("/turns/trip-1", """{"message":"Book hotel-1 for two nights."}""")
        assertEquals(HttpStatusCode.Conflict, again.status)
        val resumed = client.send("/turns/trip-1/resume")
        assertEquals(HttpStatusCode.OK, resumed.status, resumed.bodyAsText())
        assertEquals("awaiting_approval", resumed.json().text("status"))
        assertEquals(emptyList(), desk.bookings)
    }

    @Test
    fun `a rate limit on resume before any write keeps the turn and repeating the resume goes on`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)
        desk.rateLimits.set(2)
        client.send("/turns/trip-1", """{"message":"Book hotel-1 for two nights."}""")

        val failed = client.send("/turns/trip-1/resume")
        val error = failed.json().error()
        assertEquals(HttpStatusCode.TooManyRequests, failed.status)
        assertTrue(error.retryable(), error.toString())
        val resumed = client.send("/turns/trip-1/resume")

        assertEquals(HttpStatusCode.OK, resumed.status, resumed.bodyAsText())
        assertEquals("awaiting_approval", resumed.json().text("status"))
    }

    @Test
    fun `a run timeout on start keeps the turn, says to resume and is not retryable for start`() = testApplication {
        val desk = FlakyDesk(runTimeout = 500.milliseconds)
        serve(desk)
        desk.stalls.set(1)

        val started = client.send("/turns/trip-1", """{"message":"Book hotel-1 for two nights."}""")
        val error = started.json().error()
        assertEquals(HttpStatusCode.GatewayTimeout, started.status)
        assertEquals("timeout", error.text("type"))
        assertFalse(error.retryable(), error.toString())
        assertTrue("resume" in error.text("message"), error.text("message"))

        val resumed = client.send("/turns/trip-1/resume")
        assertEquals(HttpStatusCode.OK, resumed.status, resumed.bodyAsText())
        assertEquals("awaiting_approval", resumed.json().text("status"))
    }

    @Test
    fun `turn routes never say retryable after a write ran, and a later resume does not run the write again`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)

        client.pausedAndApproved("trip-1")
        desk.rateLimits.set(1)
        val failed = client.send("/turns/trip-1/resume")
        val error = failed.json().error()
        assertEquals(HttpStatusCode.TooManyRequests, failed.status)
        assertEquals("rate_limited", error.text("type"))
        assertFalse(error.retryable(), error.toString())
        assertTrue("A write tool already ran" in error.text("message"), error.text("message"))
        assertEquals(listOf("hotel-1"), desk.bookings)

        client.pausedAndApproved("trip-2")
        desk.rateLimits.set(1)
        val streamed = sseError(client.send("/turns/trip-2/resume/stream").bodyAsText())
        assertEquals("rate_limited", streamed.text("type"))
        assertFalse(streamed.retryable(), streamed.toString())
        assertTrue("A write tool already ran" in streamed.text("message"), streamed.text("message"))
        assertEquals(listOf("hotel-1", "hotel-1"), desk.bookings)

        for (runId in listOf("trip-1", "trip-2")) {
            val done = client.send("/turns/$runId/resume")
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
            assertEquals("Result: booked hotel-1 for 2 nights", done.json().text("text"))
        }
        assertEquals(listOf("hotel-1", "hotel-1"), desk.bookings)
    }

    @Test
    fun `an error that ended the turn is not retryable on the turn routes and says to start a new turn`() = testApplication {
        val desk = FlakyDesk()
        serve(desk)
        client.pausedAndApproved("trip-1")
        desk.toolTimeouts.set(1)

        val failed = client.send("/turns/trip-1/resume")
        val error = failed.json().error()
        assertEquals(HttpStatusCode.GatewayTimeout, failed.status)
        assertEquals("tool_timeout", error.text("type"))
        assertFalse(error.retryable(), error.toString())
        assertTrue("new run id" in error.text("message"), error.text("message"))

        val again = client.send("/turns/trip-1/resume")
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("run_finished", again.json().error().text("type"))
        assertEquals(emptyList(), desk.bookings)
    }
}
