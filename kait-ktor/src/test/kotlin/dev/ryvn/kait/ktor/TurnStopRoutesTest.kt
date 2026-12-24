@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Parcel(val item: String)

/** The stop route of a turn, and the note a decision carries, as an owner's client calls them. */
class TurnStopRoutesTest {
    private val shipped = CopyOnWriteArrayList<String>()
    private val store = InMemoryExecutionStore()

    @Volatile
    private var during: suspend () -> Unit = {}

    private fun agent(approval: Boolean): Agent<String> = createAgent<String> {
        model = FakeModel { request ->
            val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
            if (outputs.isEmpty()) {
                val calls = listOf("lamp", "chair").map { ToolCall("call-$it", "ship", buildJsonObject { put("item", it) }) }
                ModelResponse(Message.Assistant("", calls), Usage(3, 2), FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant(outputs.joinToString { it.text }), Usage(2, 1), FinishReason.Stop)
            }
        }
        executionStore = store
        tools {
            writeTool<Parcel>(
                "ship", "Ship an item", allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { parcel, user -> "ship:$user:${parcel.item}" },
                approval = if (!approval) null else requireApproval(
                    principal = { _, user -> user }, tenant = { _, _ -> "demo" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 30.minutes, onlyWhen = { parcel, _ -> parcel.item == "chair" },
                ),
            ) { parcel, _, _ ->
                during()
                shipped += parcel.item
                "shipped ${parcel.item}"
            }
        }
    }

    private fun ApplicationTestBuilder.app(approval: Boolean = false) = application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            heartbeatInterval = null
        }
        routing { kaitTurns(agent(approval), context = { call -> call.request.headers["X-User"]!! }) }
    }

    private suspend fun HttpClient.send(path: String, body: String? = "{}", user: String? = "alice"): HttpResponse = post("/turns/$path") {
        user?.let { header("X-User", it) }
        contentType(ContentType.Application.Json)
        body?.let { setBody(it) }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.errorType(): String = getValue("error").jsonObject.text("type")

    private suspend fun stored() = store.loadRun(runIdFor("alice", "trip-1"))!!

    /** Starts the turn and sends [stop] while the first of its two writes runs; the answers of the stop and of the start. */
    private suspend fun HttpClient.stopDuringTheWrite(stop: String): Pair<JsonObject, JsonObject> = coroutineScope {
        val writing = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        during = {
            writing.complete(Unit)
            asked.await()
        }
        val started = async { send("trip-1", """{"message":"Ship both."}""") }
        writing.await()
        val answer = send("trip-1/stop", stop)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        asked.complete(Unit)
        during = {}
        answer.json() to started.await().json()
    }

    @Test
    fun `a stop while another request runs the turn lets its write end and finishes the turn`() = testApplication {
        app()

        val (stop, turn) = client.stopDuringTheWrite("{}")

        assertEquals(listOf("trip-1", "stop_requested", "false"), listOf("runId", "status", "resumable").map { stop.text(it) })
        assertEquals(listOf("trip-1", "stopped", "false"), listOf("runId", "status", "resumable").map { turn.text(it) })
        assertEquals(listOf("lamp"), shipped)
        assertEquals(RunStatus.Finished, stored().run.status)
        assertEquals("stopped", client.send("trip-1/stop").json().text("status"))
        assertEquals("run_finished", client.send("trip-1/resume").json().errorType())
    }

    @Test
    fun `a resumable stop leaves the turn to a later resume request, and the principal and the reason are kept with the request`() =
        testApplication {
            app()

            val (stop, turn) = client.stopDuringTheWrite("""{"resumable":true,"reason":"wrong address"}""")

            assertEquals("stop_requested" to "true", stop.text("status") to stop.text("resumable"))
            assertEquals("stopped" to "true", turn.text("status") to turn.text("resumable"))
            assertFalse("wrong address" in stop.toString() + turn)
            val request = store.stopRequest(runIdFor("alice", "trip-1"))!!
            assertEquals("alice" to "wrong address", request.by to request.reason)
            assertEquals("completed", client.send("trip-1/resume").json().text("status"))
            assertEquals(listOf("lamp", "chair"), shipped)
        }

    @Test
    fun `a turn that waits for a person is stopped at once`() = testApplication {
        app(approval = true)
        assertEquals("awaiting_approval", client.send("trip-1", """{"message":"Ship both."}""").json().text("status"))

        val stop = client.send("trip-1/stop", """{"resumable":false}""").json()

        assertEquals("stopped" to "false", stop.text("status") to stop.text("resumable"))
        assertEquals("run_finished", client.send("trip-1/resume").json().errorType())
        assertFalse("chair" in shipped)
    }

    @Test
    fun `another principal's stop is answered as for a turn that does not exist, and one without a principal is refused`() = testApplication {
        app(approval = true)
        client.send("trip-1", """{"message":"Ship both."}""")

        val other = client.send("trip-1/stop", user = "mallory")
        val missing = client.send("trip-2/stop")

        assertEquals(HttpStatusCode.NotFound to HttpStatusCode.NotFound, other.status to missing.status)
        assertEquals(missing.json().getValue("error").jsonObject.text("message"), other.json().getValue("error").jsonObject.text("message"))
        assertEquals(HttpStatusCode.Unauthorized, client.send("trip-1/stop", user = null).status)
        assertNull(store.stopRequest(runIdFor("alice", "trip-1")))
    }

    @Test
    fun `a stop body with a wrong field is a bad request and asks for nothing`() = testApplication {
        app(approval = true)
        client.send("trip-1", """{"message":"Ship both."}""")

        val wrong = listOf(
            "", "[]", """{"resumeable":true}""", """{"resumable":"true"}""", """{"by":"eve"}""", """{"reason":""}""",
            """{"reason":7}""", """{"reason":"a\nb"}""", """{"reason":"${"r".repeat(1001)}"}""",
        )
        for (body in wrong) {
            val answer = client.send("trip-1/stop", body)
            assertEquals(HttpStatusCode.BadRequest, answer.status, body)
            assertEquals("bad_request", answer.json().errorType())
        }
        assertNull(store.stopRequest(runIdFor("alice", "trip-1")))
        assertEquals(HttpStatusCode.OK, client.send("trip-1/stop", """{"reason":"${"r".repeat(1000)}"}""").status)
    }

    @Test
    fun `a decision's note is kept with the approval and answered by no route, and a wrong one records nothing`() = testApplication {
        app(approval = true)
        val asked = client.send("trip-1", """{"message":"Ship both."}""").json()
        val id = asked.getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
        for (note in listOf("\"\"", "7", "\"a\\nb\"", "\"${"n".repeat(1001)}\"")) {
            val answer = client.send("trip-1/decisions", """{"approvalId":"$id","decision":"approve","note":$note}""")
            assertEquals(HttpStatusCode.BadRequest, answer.status, note)
        }
        assertNull(stored().approvals.single().decidedBy)

        val decided = client.send("trip-1/decisions", """{"approvalId":"$id","decision":"approve","note":"ticket 4711"}""")
        val done = client.send("trip-1/resume")

        assertEquals("ticket 4711", stored().approvals.single().note)
        assertEquals("completed", done.json().text("status"))
        assertFalse("ticket 4711" in decided.bodyAsText() + done.bodyAsText())
    }
}
