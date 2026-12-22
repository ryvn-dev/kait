@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class RoomBooking(val hotelId: String, val nights: Int)

private class Visitor(val user: String)

/** One booking agent over one store, as every request of a test application uses it. */
private class TurnDesk {
    val bookings = CopyOnWriteArrayList<String>()
    val store = InMemoryExecutionStore()
    val agent: Agent<Visitor> = createAgent<Visitor> {
        model = FakeModel { request ->
            val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (output == null) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(ToolCall("call_1", "book_room", buildJsonObject { put("hotelId", "hotel-1"); put("nights", 2) })),
                    ),
                    Usage(3, 2),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Result: ${output.text}"), Usage(2, 1), FinishReason.Stop)
            }
        }
        executionStore = store
        tools {
            writeTool<RoomBooking>(
                "book_room",
                "Book a room",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, visitor -> "book:${visitor.user}:${input.hotelId}" },
                approval = requireApproval(
                    principal = { _, visitor -> visitor.user },
                    tenant = { _, _ -> "demo" },
                    domainVersion = { _, _ -> "rooms@1" },
                    approvers = { approval, by -> by == approval.binding.principal },
                    expiresIn = 30.minutes,
                ),
            ) { input, _, _ ->
                bookings += input.hotelId
                "booked ${input.hotelId} for ${input.nights} nights"
            }
        }
    }
}

private fun ApplicationTestBuilder.turnApp(desk: TurnDesk, anonymous: Boolean = false) {
    application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            allowAnonymous = anonymous
            heartbeatInterval = null
        }
        routing {
            kaitTurns(desk.agent, context = { call -> Visitor(call.request.headers["X-User"] ?: "nobody") })
        }
    }
}

private suspend fun HttpClient.send(path: String, user: String?, body: String? = null): HttpResponse =
    post(path) {
        user?.let { header("X-User", it) }
        contentType(ContentType.Application.Json)
        if (body != null) setBody(body)
    }

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.errorType(): String = getValue("error").jsonObject.text("type")

private suspend fun HttpClient.startPaused(user: String = "alice", runId: String = "trip-1"): String {
    val started = send("/turns/$runId", user, """{"message":"Book hotel-1 for two nights."}""")
    assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
    val body = started.json()
    assertEquals("awaiting_approval", body.text("status"))
    return body.getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
}

class TurnRoutesTest {
    @Test
    fun `a turn pauses, is decided and resumes over HTTP and the write runs once`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)

        val started = client.send("/turns/trip-1", "alice", """{"message":"Book hotel-1 for two nights."}""")
        val turn = started.json()
        assertEquals(HttpStatusCode.OK, started.status)
        assertEquals("trip-1", turn.text("runId"))
        assertEquals("awaiting_approval", turn.text("status"))
        val pending = turn.getValue("approvals").jsonArray.single().jsonObject
        assertEquals("call_1", pending.text("toolCallId"))
        assertEquals("book_room", pending.text("toolName"))
        assertEquals(JsonNull, pending.getValue("arguments"))
        assertTrue(pending.containsKey("expiresAt"))
        assertEquals(emptyList(), desk.bookings)

        val listed = client.get("/turns/trip-1/approvals") { header("X-User", "alice") }
        assertEquals(HttpStatusCode.OK, listed.status)
        assertEquals(
            pending.text("approvalId"),
            listed.json().getValue("approvals").jsonArray.single().jsonObject.text("approvalId"),
        )

        val decided = client.send(
            "/turns/trip-1/decisions", "alice", """{"approvalId":"${pending.text("approvalId")}","decision":"approve"}""",
        )
        assertEquals(HttpStatusCode.OK, decided.status, decided.bodyAsText())
        assertEquals(0, decided.json().getValue("approvals").jsonArray.size)
        assertEquals(emptyList(), desk.bookings)

        val resumed = client.send("/turns/trip-1/resume", "alice")
        val done = resumed.json()
        assertEquals(HttpStatusCode.OK, resumed.status, done.toString())
        assertEquals("completed", done.text("status"))
        assertEquals("Result: booked hotel-1 for 2 nights", done.text("text"))
        assertEquals("STOP", done.text("finishReason"))
        assertEquals(listOf("hotel-1"), desk.bookings)
    }

    @Test
    fun `the owner key is the principal, and another principal's turn answers like one that does not exist`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()

        val foreign = listOf(
            client.get("/turns/trip-1/approvals") { header("X-User", "mallory") },
            client.send("/turns/trip-1/decisions", "mallory", """{"approvalId":"$id","decision":"approve"}"""),
            client.send("/turns/trip-1/resume", "mallory"),
        )
        val missing = listOf(
            client.get("/turns/trip-9/approvals") { header("X-User", "alice") },
            client.send("/turns/trip-9/decisions", "alice", """{"approvalId":"$id","decision":"approve"}"""),
            client.send("/turns/trip-9/resume", "alice"),
        )

        for (response in foreign + missing) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("not_found", response.json().errorType())
        }
        assertEquals(foreign.map { it.bodyAsText() }, missing.map { it.bodyAsText() })
        assertEquals(1, desk.store.loadRun(runIdFor("alice", "trip-1"))!!.approvals.size)
        assertEquals(dev.ryvn.kait.ApprovalState.Pending, desk.store.loadRun(runIdFor("alice", "trip-1"))!!.approvals.single().state)
        assertEquals(emptyList(), desk.bookings)
        // Mallory's own trip-1 is a separate turn; alice's run id in a body or header is never read.
        assertEquals(HttpStatusCode.OK, client.send("/turns/trip-1", "mallory", """{"message":"Book."}""").status)
    }

    @Test
    fun `a decider the approver rule refuses is refused and nothing is recorded`() = testApplication {
        val desk = object {
            val bookings = CopyOnWriteArrayList<String>()
            val store = InMemoryExecutionStore()
        }
        val agent = createAgent<Visitor> {
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) {
                    ModelResponse(
                        Message.Assistant("", listOf(ToolCall("call_1", "book_room", buildJsonObject { put("hotelId", "hotel-1"); put("nights", 1) }))),
                        Usage(1, 1),
                        FinishReason.ToolCalls,
                    )
                } else {
                    ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
                }
            }
            executionStore = desk.store
            tools {
                writeTool<RoomBooking>(
                    "book_room",
                    "Book a room",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "book:${input.hotelId}" },
                    approval = requireApproval(
                        principal = { _, visitor -> visitor.user },
                        tenant = { _, _ -> "demo" },
                        domainVersion = { _, _ -> "rooms@1" },
                        approvers = { _, by -> by.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                ) { input, _, _ ->
                    desk.bookings += input.hotelId
                    "booked"
                }
            }
        }
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitTurns(agent, context = { call -> Visitor(call.request.headers["X-User"] ?: "nobody") }) }
        }
        val id = client.startPaused()

        val refused = client.send("/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"approve","by":"manager-bob"}""")

        assertEquals(HttpStatusCode.Forbidden, refused.status)
        val error = refused.json().getValue("error").jsonObject
        assertEquals("approver_refused", error.text("type"))
        assertEquals("false", error.text("retryable"))
        assertEquals("KAIT-E126", error.text("code"))
        assertEquals(dev.ryvn.kait.ApprovalState.Pending, desk.store.loadRun(runIdFor("alice", "trip-1"))!!.approvals.single().state)
        assertEquals(emptyList(), desk.bookings)
    }

    @Test
    fun `a rejection's message reaches the model on a later resume request`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()

        val rejected = client.send(
            "/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"reject","message":"Too expensive"}""",
        )
        assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())
        val done = client.send("/turns/trip-1/resume", "alice").json()

        assertEquals("completed", done.text("status"))
        assertTrue("was denied: Too expensive" in done.text("text"), done.text("text"))
        assertEquals(emptyList(), desk.bookings)
    }

    @Test
    fun `decision arguments nested deeper than 64 levels are a bad request with KAIT-E142 and record nothing`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()
        val deep = "{\"a\":".repeat(65) + "1" + "}".repeat(65)

        val refused = client.send("/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"approve","arguments":$deep}""")

        assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
        assertEquals("KAIT-E142", refused.json().getValue("error").jsonObject.text("code"))
        val pending = client.get("/turns/trip-1/approvals") { header("X-User", "alice") }.json()
        assertEquals(id, pending.getValue("approvals").jsonArray.single().jsonObject.text("approvalId"))
    }

    @Test
    fun `a rejection message over 1000 characters or with a control character is a bad request and records nothing`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()

        for (message in listOf("x".repeat(1001), "Too\\nexpensive", "Too\\u0007expensive")) {
            val refused = client.send(
                "/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"reject","message":"$message"}""",
            )
            assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
            assertEquals("bad_request", refused.json().errorType())
        }
        val pending = client.get("/turns/trip-1/approvals") { header("X-User", "alice") }.json()
        assertEquals(id, pending.getValue("approvals").jsonArray.single().jsonObject.text("approvalId"))
    }

    @Test
    fun `a decision body that is not one approve or reject with a message is a bad request`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()

        val bodies = listOf(
            "not json",
            """{"decision":"approve"}""",
            """{"approvalId":"$id","decision":"maybe"}""",
            """{"approvalId":"$id","decision":"reject"}""",
            """{"approvalId":"$id","decision":"reject","message":" "}""",
        )
        for (body in bodies) {
            val response = client.send("/turns/trip-1/decisions", "alice", body)
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertEquals("bad_request", response.json().errorType(), body)
        }
        val unknown = client.send("/turns/trip-1/decisions", "alice", """{"approvalId":"nope","decision":"approve"}""")
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertEquals("approval_not_found", unknown.json().errorType())
        assertEquals(dev.ryvn.kait.ApprovalState.Pending, desk.store.loadRun(runIdFor("alice", "trip-1"))!!.approvals.single().state)
    }

    @Test
    fun `a second resume of a finished turn is a conflict and the write does not run again`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()
        client.send("/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"approve"}""")

        val first = client.send("/turns/trip-1/resume", "alice")
        val second = client.send("/turns/trip-1/resume", "alice")

        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(HttpStatusCode.Conflict, second.status)
        val error = second.json().getValue("error").jsonObject
        assertEquals("run_finished", error.text("type"))
        assertEquals("false", error.text("retryable"))
        assertEquals(
            "This turn has finished and was not run again. It may have done its work, so read the conversation before " +
                "sending the message again.",
            error.text("message"),
        )
        assertEquals(listOf("hotel-1"), desk.bookings)
        val listed = client.get("/turns/trip-1/approvals") { header("X-User", "alice") }
        assertEquals(HttpStatusCode.Conflict, listed.status)
        assertEquals("run_finished", listed.json().errorType())
    }

    @Test
    fun `a resume while the approval is still pending answers the same pending approvals and runs nothing`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        val id = client.startPaused()

        val resumed = client.send("/turns/trip-1/resume", "alice").json()

        assertEquals("awaiting_approval", resumed.text("status"))
        assertEquals(id, resumed.getValue("approvals").jsonArray.single().jsonObject.text("approvalId"))
        assertEquals(emptyList(), desk.bookings)
    }

    @Test
    fun `the SSE forms send the run's events and end with the turn`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)

        val started = client.send("/turns/trip-1/stream", "alice", """{"message":"Book hotel-1 for two nights."}""")
        assertEquals(HttpStatusCode.OK, started.status)
        assertEquals(ContentType.Text.EventStream, started.contentTypeOrNull())
        val startEvents = sseEvents(started.bodyAsText())
        assertEquals("turn", startEvents.last().first)
        val paused = Json.parseToJsonElement(startEvents.last().second).jsonObject
        assertEquals("awaiting_approval", paused.text("status"))
        val id = paused.getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
        client.send("/turns/trip-1/decisions", "alice", """{"approvalId":"$id","decision":"approve"}""")

        val resumed = client.send("/turns/trip-1/resume/stream", "alice")
        val events = sseEvents(resumed.bodyAsText())

        assertEquals(listOf("tool_started", "tool_finished", "turn"), events.map { it.first }.filter { it != "token" })
        val done = Json.parseToJsonElement(events.last().second).jsonObject
        assertEquals("completed", done.text("status"))
        assertEquals("trip-1", done.text("runId"))
        assertEquals(listOf("hotel-1"), desk.bookings)

        val again = sseEvents(client.send("/turns/trip-1/resume/stream", "alice").bodyAsText())
        assertEquals("error", again.last().first)
        assertEquals("run_finished", Json.parseToJsonElement(again.last().second).jsonObject.errorType())
        assertEquals(listOf("hotel-1"), desk.bookings)
    }

    @Test
    fun `a request without a principal is refused even when anonymous chat is allowed`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk, anonymous = true)

        val responses = listOf(
            client.send("/turns/trip-1", null, """{"message":"Book."}"""),
            client.send("/turns/trip-1/stream", null, """{"message":"Book."}"""),
            client.get("/turns/trip-1/approvals"),
            client.send("/turns/trip-1/decisions", null, """{"approvalId":"a","decision":"approve"}"""),
            client.send("/turns/trip-1/resume", null),
            client.send("/turns/trip-1/resume/stream", null),
        )

        for (response in responses) {
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("unauthorized", response.json().errorType())
        }
        assertEquals(null, desk.store.loadRun(anonymousRunIdFor("trip-1")))
    }

    @Test
    fun `registering turn routes without a principal resolver fails`() {
        val failure = assertFailsWith<KaitConfigurationException> {
            testApplication {
                application {
                    install(Kait) { allowAnonymous = true }
                    routing { kaitTurns(TurnDesk().agent, context = { Visitor("x") }) }
                }
                client.get("/")
            }
        }
        assertTrue("principalId" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `turnOwnerFor is the owner the routes start turns for`() = testApplication {
        val desk = TurnDesk()
        turnApp(desk)
        client.startPaused()

        val pending = desk.agent.pendingApprovals(runIdFor("alice", "trip-1"), turnOwnerFor("alice"))

        assertEquals(1, pending.size)
    }
}

private fun HttpResponse.contentTypeOrNull(): ContentType? =
    headers["Content-Type"]?.let { ContentType.parse(it).withoutParameters() }

/** The named events of an SSE body, comments dropped, as (event, data) pairs. */
private fun sseEvents(body: String): List<Pair<String, String>> =
    body.split("\n\n").mapNotNull { block ->
        val lines = block.lines().filter { it.isNotBlank() && !it.startsWith(":") }
        val event = lines.firstOrNull { it.startsWith("event: ") }?.removePrefix("event: ") ?: return@mapNotNull null
        event to lines.filter { it.startsWith("data: ") }.joinToString("\n") { it.removePrefix("data: ") }
    }
