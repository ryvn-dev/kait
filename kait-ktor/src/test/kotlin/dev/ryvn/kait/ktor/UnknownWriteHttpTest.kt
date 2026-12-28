@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Bill(val order: String)

/** What a client of the turn routes is told of a write whose outcome is not known: that it is, why, and since when. */
class UnknownWriteHttpTest {
    private var now = Instant.parse("2020-01-05T10:00:00Z")
    private val store = InMemoryExecutionStore(
        clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        },
    )
    private var payments = 0

    private val agent = createAgent<Unit> {
        model = FakeModel { request ->
            val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (output == null) {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "7") }))))
            } else {
                ModelResponse(Message.Assistant("read: ${output.text}"))
            }
        }
        maxRetries = 0
        timeout = 2.minutes
        executionStore = store
        tools {
            writeTool<Bill>("pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { bill, _ -> "pay:${bill.order}" }) { _, _, _ ->
                payments++
                throw IOException("the bank at db-7 closed the connection")
            }
        }
    }

    private suspend fun HttpClient.send(path: String, body: String? = null): HttpResponse = post(path) {
        header("X-User", "alice")
        contentType(ContentType.Application.Json)
        if (body != null) setBody(body)
    }

    private suspend fun HttpResponse.error(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject.getValue("error").jsonObject

    /** The type, why and since of an error body, which names neither the key nor the failure behind it. */
    private fun JsonObject.told(): List<String?> {
        assertFalse("pay:7" in toString() || "db-7" in toString(), toString())
        return listOf("type", "why", "since").map { this[it]?.jsonPrimitive?.content }
    }

    @Test
    fun `the answers say why and since when until the write is settled, on the JSON routes and the stream`() = testApplication {
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitTurns(agent, context = { }) }
        }
        val since = "2020-01-05T10:00:00Z"

        assertEquals(listOf("unknown_outcome", "no_check", since), client.send("/turns/t1", """{"message":"Pay order 7."}""").error().told())
        assertEquals(listOf("step_running", "still_running", since), client.send("/turns/t1/resume").error().told())
        now = now.plus(Duration.ofHours(1))
        assertEquals(listOf("unknown_outcome", "no_check", since), client.send("/turns/t1/resume").error().told())
        val event = client.send("/turns/t1/resume/stream").bodyAsText().substringAfter("event: error\ndata: ").substringBefore("\n")
        assertEquals(listOf("unknown_outcome", "no_check", since), Json.parseToJsonElement(event).jsonObject.getValue("error").jsonObject.told())
        assertEquals(1, payments)

        val open = store.openWrites().single()
        store.reconcileCompleted(open.runId, open.step, "receipt 7", by = "ann@acme")

        val done = Json.parseToJsonElement(client.send("/turns/t1/resume").bodyAsText()).jsonObject
        assertEquals("read: receipt 7", done.getValue("text").jsonPrimitive.content)
        assertEquals(1, payments)
    }

    @Test
    fun `each reason has its word, kept when the body is written again, and no other failure has one`() {
        val at = Instant.parse("2020-01-05T10:00:00Z")
        fun conflict(why: UnknownWhy, reason: ExecutionConflictReason = ExecutionConflictReason.StepOutcomeUnknown) = ExecutionConflictException(
            "r1", reason, null, null, StepKey("pay", 1), null, startedHere = false, leaseUntil = null, unknown = WriteOutcome.Unknown("pay:7", why, at, null),
        )
        val words = mapOf(
            UnknownWhy.NoCheck to "no_check", UnknownWhy.NothingFound to "nothing_found",
            UnknownWhy.CheckFailed("db-7 is down") to "check_failed", UnknownWhy.StillRunning to "still_running",
        )
        for ((why, word) in words) for (afterWrite in listOf(false, true)) {
            val (_, body) = turnHttpError(conflict(why), afterWrite)
            val error = body.inRun("t1").error
            assertEquals(listOf("unknown_outcome", word, at.toString(), "t1"), listOf(error.type, error.why, error.since, error.runId))
            assertFalse("db-7" in error.toString() || "pay:7" in error.toString(), error.toString())
        }
        val other = turnHttpError(conflict(UnknownWhy.NoCheck, ExecutionConflictReason.RunFinished), afterWrite = false).second.error
        assertEquals(listOf(null, null), listOf(other.why, other.since))
    }
}
