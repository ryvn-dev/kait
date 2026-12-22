@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.withBudget
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.TestApplication
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class HotelBooking(val hotelId: String)

private data class ConfirmedIntent(val intentId: String)

private class BookingRun(private val toolGate: CompletableDeferred<Unit>? = null, private val rateLimitAfterWrite: Boolean = false) {
    val executions = AtomicInteger()
    val bookings = ConcurrentHashMap<String, String>()
    val toolEntered = CompletableDeferred<Unit>()
    val model = FakeModel { request ->
        if (rateLimitAfterWrite && request.messages.any { it is Message.ToolOutput }) throw RateLimitException()
        if (request.messages.none { it is Message.ToolOutput }) {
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
        this.model = this@BookingRun.model
        maxRetries = 0
        tools {
            writeTool<HotelBooking>(
                "create_booking",
                "Create a booking",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, intent -> intent.intentId },
            ) { input, _, key ->
                executions.incrementAndGet()
                toolEntered.complete(Unit)
                toolGate?.await()
                bookings.computeIfAbsent(key) { "booking for ${input.hotelId}" }
            }
        }
    }
}

private fun ApplicationTestBuilder.serveRuns(
    booking: BookingRun,
    maxEventsPerRun: Int = 1024,
    maxRuns: Int = 1000,
    anonymous: Boolean = false,
): () -> RunRegistry<ConfirmedIntent> {
    lateinit var runs: RunRegistry<ConfirmedIntent>
    application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            allowAnonymous = anonymous
            heartbeatInterval = null
        }
        runs = RunRegistry(booking.agent, this, maxEventsPerRun = maxEventsPerRun, maxRuns = maxRuns)
        routing {
            kaitRuns(runs, context = { call -> ConfirmedIntent(call.request.headers["X-Intent"] ?: "missing") }, path = "/runs")
        }
    }
    return { runs }
}

private suspend fun HttpClient.startRun(user: String, runId: String, message: String = "Book hotel-1."): HttpResponse =
    post("/runs/$runId") {
        contentType(ContentType.Application.Json)
        header("X-User", user)
        header("X-Intent", runId)
        setBody("""{"message":"$message"}""")
    }

/** Reads SSE event blocks (comments dropped) until the stream ends or [stopAfter] holds; leaving early disconnects. */
private suspend fun HttpClient.watch(
    path: String,
    user: String,
    lastEventId: String? = null,
    stopAfter: (String) -> Boolean = { false },
): List<String> = prepareGet(path) {
    header("X-User", user)
    lastEventId?.let { header("Last-Event-ID", it) }
}.execute { response ->
    if (response.status != HttpStatusCode.OK) fail("${response.status}: ${response.bodyAsText()}")
    val channel = response.bodyAsChannel()
    val events = mutableListOf<String>()
    val block = mutableListOf<String>()
    while (true) {
        val line = channel.readLine() ?: break
        when {
            line.startsWith(":") -> Unit
            line.isNotEmpty() -> block += line
            block.isNotEmpty() -> {
                events += block.joinToString("\n")
                block.clear()
                if (stopAfter(events.last())) break
            }
        }
    }
    events
}

private fun String.eventId(): String = lines().first { it.startsWith("id: ") }.removePrefix("id: ")

private fun String.dataField(name: String): String =
    Json.parseToJsonElement(lines().first { it.startsWith("data: ") }.removePrefix("data: "))
        .jsonObject.getValue(name).jsonPrimitive.content

class RunObservationTest {

    @Test
    fun `an observer of a run that failed after a write ran is never told to retry`() = testApplication {
        val booking = BookingRun(rateLimitAfterWrite = true)
        serveRuns(booking)
        assertEquals(HttpStatusCode.Accepted, client.startRun("alice", "intent-1").status)

        val events = client.watch("/runs/intent-1/events", "alice")

        val last = events.last()
        assertTrue("event: error" in last, events.toString())
        val error = Json.parseToJsonElement(last.lines().first { it.startsWith("data: ") }.removePrefix("data: "))
            .jsonObject.getValue("error").jsonObject
        assertEquals("rate_limited", error.getValue("type").jsonPrimitive.content)
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean, error.toString())
        assertTrue("A write tool already ran" in error.getValue("message").jsonPrimitive.content, error.toString())
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `two frontends observing one managed run see one execution and book once`() = testApplication {
        val toolGate = CompletableDeferred<Unit>()
        val booking = BookingRun(toolGate)
        serveRuns(booking)

        // Given a booking run started once through the runtime for intent-1, returning a run id.
        val started = client.startRun("alice", "intent-1")
        assertEquals(HttpStatusCode.Accepted, started.status)
        assertEquals("""{"runId":"intent-1","started":true}""", started.bodyAsText())

        // When two frontends subscribe to that run id over SSE, and one of them disconnects and re-subscribes.
        val firstVisit = client.watch("/runs/intent-1/events", "alice") { "event: tool_started" in it }
        val (whole, resumed) = coroutineScope {
            val second = async { client.watch("/runs/intent-1/events", "alice") }
            val again = async { client.watch("/runs/intent-1/events", "alice", lastEventId = firstVisit.last().eventId()) }
            booking.toolEntered.await()
            toolGate.complete(Unit)
            second.await() to again.await()
        }

        // Then all subscriptions receive the same events for the same run id, in order,
        //   no subscription starts a new execution, the model is called once per step,
        //   and create_booking executes once.
        assertEquals(whole, firstVisit + resumed)
        assertEquals((0 until whole.size).map { it.toString() }, whole.map { it.eventId() })
        assertEquals(setOf(runIdFor("alice", "intent-1")), whole.map { it.dataField("runId") }.toSet())
        assertEquals(1, whole.count { "event: completed" in it })
        assertTrue("event: completed" in whole.last(), whole.toString())
        assertEquals(2, booking.model.requests.size)
        assertEquals(1, booking.executions.get())
        assertEquals(1, booking.bookings.size)
    }

    @Test
    fun `a run started by a request inside withBudget is bounded by that budget`() = testApplication {
        val booking = BookingRun()
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            intercept(ApplicationCallPipeline.Plugins) { withBudget(maxTokens = 2) { proceed() } }
            val runs = RunRegistry(booking.agent, this)
            routing {
                kaitRuns(runs, context = { call -> ConfirmedIntent(call.request.headers["X-Intent"] ?: "missing") }, path = "/runs")
            }
        }

        assertEquals(HttpStatusCode.Accepted, client.startRun("alice", "intent-1").status)
        val events = client.watch("/runs/intent-1/events", "alice")

        val failure = events.last()
        assertTrue(failure.startsWith("event: error"), events.toString())
        assertTrue("\"code\":\"KAIT-E111\"" in failure && "\"type\":\"budget_exceeded\"" in failure, failure)
        assertEquals(1, booking.model.requests.size)
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `a frontend that disconnects mid-stream resumes from Last-Event-ID after the run finished without it`() = testApplication {
        val toolGate = CompletableDeferred<Unit>()
        val booking = BookingRun(toolGate)
        val runs = serveRuns(booking)
        client.startRun("alice", "intent-1")

        val beforeDisconnect = client.watch("/runs/intent-1/events", "alice") { "event: tool_started" in it }
        toolGate.complete(Unit)
        val finished = runs().observe(runIdFor("alice", "intent-1"))!!.toList()
        val resumed = client.watch("/runs/intent-1/events", "alice", lastEventId = beforeDisconnect.last().eventId())
        val fromQuery = client.watch("/runs/intent-1/events?from=0", "alice")

        assertEquals(finished.size, beforeDisconnect.size + resumed.size)
        assertEquals(beforeDisconnect.last().eventId().toLong() + 1, resumed.first().eventId().toLong())
        assertEquals(fromQuery, beforeDisconnect + resumed)
        assertEquals(1, resumed.count { "event: completed" in it })
        assertEquals(1, booking.executions.get())
        for (badCursor in listOf("abc", "-1", "99")) {
            val response = client.get("/runs/intent-1/events") {
                header("X-User", "alice")
                header("Last-Event-ID", badCursor)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, badCursor)
        }
    }

    @Test
    fun `another principal cannot observe or attach to a run and gets 404`() = testApplication {
        val booking = BookingRun()
        serveRuns(booking)
        client.startRun("alice", "intent-1")

        val observed = client.get("/runs/intent-1/events") { header("X-User", "bob") }
        val unauthenticated = client.get("/runs/intent-1/events")
        val bobStart = client.startRun("bob", "intent-1", message = "Book hotel-2.")

        assertEquals(HttpStatusCode.NotFound, observed.status)
        assertTrue("\"type\":\"not_found\"" in observed.bodyAsText(), observed.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
        assertEquals(HttpStatusCode.Accepted, bobStart.status, bobStart.bodyAsText())
        val alice = client.watch("/runs/intent-1/events", "alice")
        assertEquals(setOf(runIdFor("alice", "intent-1")), alice.map { it.dataField("runId") }.toSet())
        assertTrue("event: completed" in alice.last(), alice.toString())
    }

    @Test
    fun `a second start with the same request attaches and a different request conflicts`() = testApplication {
        val booking = BookingRun()
        serveRuns(booking)

        val first = client.startRun("alice", "intent-1")
        val same = client.startRun("alice", "intent-1")
        val different = client.startRun("alice", "intent-1", message = "Book hotel-2.")
        val tooLong = client.startRun("alice", "x".repeat(129))
        client.watch("/runs/intent-1/events", "alice")

        assertEquals(HttpStatusCode.Accepted, first.status)
        assertEquals(HttpStatusCode.OK, same.status)
        assertEquals("""{"runId":"intent-1","started":false}""", same.bodyAsText())
        assertEquals(HttpStatusCode.Conflict, different.status)
        assertTrue("KAIT-E129" in different.bodyAsText() && "run_conflict" in different.bodyAsText(), different.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, tooLong.status)
        assertEquals(2, booking.model.requests.size)
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `an observer asking for evicted events gets a typed gap error instead of a partial stream`() = testApplication {
        val toolGate = CompletableDeferred<Unit>()
        val booking = BookingRun(toolGate)
        val runs = serveRuns(booking, maxEventsPerRun = 3)
        client.startRun("alice", "intent-1")
        client.watch("/runs/intent-1/events", "alice") { "event: tool_started" in it }
        val tail = coroutineScope {
            val tail = async { runs().observe(runIdFor("alice", "intent-1"), fromSequence = 1)!!.toList() }
            toolGate.complete(Unit)
            tail.await()
        }

        val fromStart = client.watch("/runs/intent-1/events", "alice")
        val kept = client.watch("/runs/intent-1/events?from=1", "alice")

        val gap = fromStart.single()
        assertTrue(gap.startsWith("event: error"), gap)
        assertTrue("\"code\":\"KAIT-E128\"" in gap && "\"type\":\"event_gap\"" in gap, gap)
        assertTrue("from sequence 0" in gap, gap)
        assertEquals(tail.map { it.sequence.toString() }, kept.map { it.eventId() })
        assertTrue("event: completed" in kept.last(), kept.toString())
    }

    @Test
    fun `current behaviour - a second stream request re-runs the turn and only the caller key prevents a second booking`() = testApplication {
        val booking = BookingRun()
        application {
            install(Kait) {
                agentWithContext(booking.agent) { call -> ConfirmedIntent(call.request.headers["X-Intent"] ?: "missing") }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }

        repeat(2) {
            val body = client.post("/chat/stream") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                header("X-Intent", "intent-1")
                setBody("""{"message":"Book hotel-1."}""")
            }.bodyAsText()
            assertTrue(body.contains("event: completed"), body)
        }

        assertEquals(4, booking.model.requests.size)
        assertEquals(2, booking.executions.get())
        assertEquals(1, booking.bookings.size)
    }
}

class RunObservationEdgeTest {

    @Test
    fun `a non-numeric or out-of-range from parameter is a bad request and starts nothing`() = testApplication {
        val booking = BookingRun()
        serveRuns(booking)
        client.startRun("alice", "intent-1")
        client.watch("/runs/intent-1/events", "alice")

        for (bad in listOf("abc", "-1", "99", "1.5", "")) {
            val response = client.get("/runs/intent-1/events?from=$bad") { header("X-User", "alice") }
            assertEquals(HttpStatusCode.BadRequest, response.status, "from=$bad")
        }
        val huge = client.get("/runs/intent-1/events") {
            header("X-User", "alice")
            header("Last-Event-ID", "99999999999999999999")
        }
        assertEquals(HttpStatusCode.BadRequest, huge.status)
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `two principals using the same run id text each get their own execution`() = testApplication {
        val booking = BookingRun()
        serveRuns(booking)

        assertEquals(HttpStatusCode.Accepted, client.startRun("alice", "intent-1").status)
        assertEquals(HttpStatusCode.Accepted, client.startRun("bob", "intent-1").status)
        val alice = client.watch("/runs/intent-1/events", "alice")
        val bob = client.watch("/runs/intent-1/events", "bob")

        assertEquals(setOf(runIdFor("alice", "intent-1")), alice.map { it.dataField("runId") }.toSet())
        assertEquals(setOf(runIdFor("bob", "intent-1")), bob.map { it.dataField("runId") }.toSet())
        assertEquals(2, booking.executions.get())
    }

    @Test
    fun `a full registry answers 503 run_capacity with its own code and runs nothing`() = testApplication {
        val gate = CompletableDeferred<Unit>()
        val booking = BookingRun(toolGate = gate)
        serveRuns(booking, maxRuns = 1)

        assertEquals(HttpStatusCode.Accepted, client.startRun("alice", "intent-1").status)
        val refused = client.startRun("alice", "intent-2")
        val error = Json.parseToJsonElement(refused.bodyAsText()).jsonObject["error"]!!.jsonObject

        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
        assertEquals("run_capacity", error["type"]!!.jsonPrimitive.content)
        assertEquals("KAIT-E131", error["code"]!!.jsonPrimitive.content)
        assertEquals("true", error["retryable"]!!.jsonPrimitive.content)
        gate.complete(Unit)
        client.watch("/runs/intent-1/events", "alice")
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `a custom route can address a run started anonymously`() = testApplication {
        val booking = BookingRun()
        val runs = serveRuns(booking, anonymous = true)

        assertEquals(HttpStatusCode.Accepted, client.startRun("", "intent-1").status)
        val events = client.watch("/runs/intent-1/events", "")

        assertEquals(setOf(anonymousRunIdFor("intent-1")), events.map { it.dataField("runId") }.toSet())
        assertTrue(runs().observe(anonymousRunIdFor("intent-1")) != null)
        assertEquals(1, booking.executions.get())
    }

    @Test
    fun `a registry closed when the application stops lets a started run finish its write`() = runBlocking {
        for (closes in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val booking = BookingRun(gate)
            lateinit var runs: RunRegistry<ConfirmedIntent>
            val server = TestApplication {
                application {
                    install(Kait) { principalId = { call -> call.request.headers["X-User"] } }
                    runs = RunRegistry(booking.agent, this)
                    if (closes) monitor.subscribe(ApplicationStopping) { runBlocking { runs.close(grace = 30.seconds) } }
                    routing { kaitRuns(runs, context = { ConfirmedIntent("intent-1") }, path = "/runs") }
                }
            }
            assertEquals(HttpStatusCode.Accepted, server.client.startRun("alice", "intent-1").status)
            booking.toolEntered.await()

            val stopping = async(Dispatchers.IO) { server.stop() }
            delay(200.milliseconds)
            gate.complete(Unit)
            stopping.await()

            assertEquals(if (closes) 1 else 0, booking.bookings.size, "closes = $closes")
        }
    }
}
