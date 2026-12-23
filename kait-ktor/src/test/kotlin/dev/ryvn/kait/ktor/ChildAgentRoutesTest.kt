@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Refund(val order: String)

/**
 * A support agent that hands refunds to a child agent, whose refund needs a manager, or anyone when [anyoneDecides]; a
 * failed call ends a [strict] one's turn.
 */
private class SupportDesk(strict: Boolean = false, anyoneDecides: Boolean = false) {
    val refunds = CopyOnWriteArrayList<String>()

    /** What the desk now answers to a delegation. */
    @Volatile
    var delegation: ToolDecision = ToolDecision.Allow

    /** Loses the connection once the end of a child agent's run was stored. */
    @Volatile
    var losing: Boolean = false

    /** Answers as a store that no longer has any child agent's run. */
    @Volatile
    var childGone: Boolean = false

    private val runs = InMemoryExecutionStore()
    private val store: RunLeases = object : RunRecords by runs, RunLeases {
        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = runs.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = runs.checkRunLease(runId)

        override suspend fun loadRun(runId: String): StoredRun? = if (childGone && isChild(runId)) null else runs.loadRun(runId)

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
            runs.saveRun(runId, status, state, expectedVersion).also {
                if (losing && isChild(runId) && status == RunStatus.Finished) throw IOException("connection reset")
            }
    }

    private fun isChild(runId: String): Boolean = runId.startsWith("kait:child:")

    private fun calls(id: String, tool: String, key: String, value: String): ModelResponse = ModelResponse(
        Message.Assistant("", listOf(ToolCall(id, tool, buildJsonObject { put(key, value) }))), Usage(1, 1), FinishReason.ToolCalls,
    )

    private fun answering(first: ModelResponse) = FakeModel { request ->
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) first else ModelResponse(Message.Assistant("Result: ${output.text}"), Usage(1, 1), FinishReason.Stop)
    }

    private val refunder: Agent<String> = createAgent<String> {
        model = answering(calls("c1", "refund", "order", "o-1"))
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund", "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, user -> "refund:$user:${refund.order}" },
                approval = requireApproval(
                    principal = { _, user -> user },
                    tenant = { _, _ -> "kait-ktor" },
                    domainVersion = { _, _ -> "orders@1" },
                    approvers = { approval, by -> anyoneDecides || by.startsWith("manager-") && by != approval.binding.principal },
                    expiresIn = 30.minutes,
                ),
            ) { refund, _, _ ->
                refunds += refund.order
                "refunded ${refund.order}"
            }
        }
    }

    val agent: Agent<String> = createAgent<String> {
        model = answering(calls("p1", "refunds", "message", "refund order o-1"))
        executionStore = store
        throwOnToolError = strict
        childAgent("refunds", refunder, "Refunds an order") { _, _ -> delegation }
    }
}

/** A turn whose child agent waits for a person, over HTTP: the root's routes and references are all a client needs. */
class ChildAgentRoutesTest {
    private fun ApplicationTestBuilder.supportApp(desk: SupportDesk) {
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitTurns(desk.agent, context = { call -> call.request.headers["X-User"] ?: "nobody" }) }
        }
    }

    private suspend fun ApplicationTestBuilder.send(path: String, user: String, body: String? = null): HttpResponse =
        client.post(path) {
            header("X-User", user)
            contentType(ContentType.Application.Json)
            if (body != null) setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    /** The data of each server-sent event in [body], in order. */
    private fun dataOf(body: String): List<String> = body.lines().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun `a manager decides a child's approval by its reference and the root's resume runs the child's write once`() = testApplication {
        val desk = SupportDesk()
        supportApp(desk)
        val started = send("/turns/t-1", "ann", """{"message":"Refund o-1."}""")
        assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
        val pending = started.json().getValue("approvals").jsonArray.single().jsonObject
        val ref = pending.text("approvalRef")
        assertFalse("kait:child:" in started.bodyAsText(), started.bodyAsText())

        val listed = client.get("/approvals/$ref") { header("X-User", "manager-bob") }
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        assertEquals(pending.text("approvalId"), listed.json().getValue("approvals").jsonArray.single().jsonObject.text("approvalId"))
        val outsider = client.get("/approvals/$ref") { header("X-User", "mallory") }
        assertEquals(HttpStatusCode.NotFound, outsider.status)

        val approved = send("/approvals/$ref/decisions", "manager-bob", """{"approvalId":"${pending.text("approvalId")}","decision":"approve"}""")
        assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
        assertEquals(emptyList(), desk.refunds)

        val done = send("/turns/t-1/resume", "ann").json()
        assertEquals("completed", done.text("status"))
        assertEquals("Result: Result: refunded o-1", done.text("text"))
        assertEquals(listOf("o-1"), desk.refunds)
        assertEquals(HttpStatusCode.Conflict, send("/turns/t-1/resume", "ann").status)
        assertEquals(listOf("o-1"), desk.refunds)
    }

    private suspend fun ApplicationTestBuilder.startedApproval(): String =
        send("/turns/t-1", "ann", "{\"message\":\"Refund o-1.\"}").json().getValue("approvals").jsonArray.single().jsonObject.text("approvalId")

    private suspend fun HttpResponse.error(): Pair<HttpStatusCode, String> = status to json().getValue("error").jsonObject.text("type")

    @Test
    fun `a decision for a child whose end was stored and not answered is no finished turn, and the turn resumes`() {
        for (strict in listOf(false, true)) testApplication { assertEndedChild(strict) }
    }

    private suspend fun ApplicationTestBuilder.assertEndedChild(strict: Boolean) {
        val desk = SupportDesk(strict, anyoneDecides = true)
        supportApp(desk)
        val approval = startedApproval()
        desk.delegation = ToolDecision.Deny("no refunds now")
        desk.losing = true
        assertEquals(HttpStatusCode.InternalServerError, send("/turns/t-1/resume", "ann").status)
        desk.losing = false
        desk.delegation = ToolDecision.Allow

        val decided = send("/turns/t-1/decisions", "ann", "{\"approvalId\":\"$approval\",\"decision\":\"approve\"}")

        assertEquals(HttpStatusCode.NotFound to "approval_not_found", decided.error())
        assertFalse("kait:child:" in decided.bodyAsText(), decided.bodyAsText())
        val resumed = send("/turns/t-1/resume", "ann")
        if (strict) {
            assertEquals(HttpStatusCode.InternalServerError to "tool_error", resumed.error())
        } else {
            assertEquals("completed", resumed.json().text("status"))
        }
        assertEquals(HttpStatusCode.Conflict to "run_finished", send("/turns/t-1/resume", "ann").error())
        assertEquals(emptyList(), desk.refunds)
    }

    @Test
    fun `a turn whose child's run is gone is not answered as a turn that does not exist`() = testApplication {
        val desk = SupportDesk()
        supportApp(desk)
        startedApproval()
        desk.childGone = true

        val resumed = send("/turns/t-1/resume", "ann")
        val streamed = send("/turns/t-1/resume/stream", "ann").bodyAsText()

        assertEquals(HttpStatusCode.Conflict to "execution_conflict", resumed.error())
        assertEquals("execution_conflict", Json.parseToJsonElement(dataOf(streamed).last()).jsonObject.getValue("error").jsonObject.text("type"))
        assertEquals(HttpStatusCode.OK, client.get("/turns/t-1/approvals") { header("X-User", "ann") }.status)
        assertEquals(HttpStatusCode.NotFound to "not_found", send("/turns/t-2/resume", "ann").error())
        assertEquals(emptyList(), desk.refunds)
    }

    @Test
    fun `the SSE form shows the child's run beside the root's and ends with the root's turn alone`() = testApplication {
        val desk = SupportDesk()
        supportApp(desk)
        val started = send("/turns/t-1/stream", "ann", """{"message":"Refund o-1."}""").bodyAsText()
        val pending = Json.parseToJsonElement(dataOf(started).last()).jsonObject.getValue("approvals").jsonArray.single().jsonObject
        send("/approvals/${pending.text("approvalRef")}/decisions", "manager-bob", """{"approvalId":"${pending.text("approvalId")}","decision":"approve"}""")

        val resumed = send("/turns/t-1/resume/stream", "ann").bodyAsText()

        val events = dataOf(resumed).map { Json.parseToJsonElement(it).jsonObject }
        assertEquals("completed", events.last().text("status"))
        assertEquals("t-1", events.last().text("runId"))
        assertEquals(1, events.count { "status" in it }, resumed)
        assertEquals(2, events.dropLast(1).map { it.text("runId") }.distinct().size, resumed)
        assertEquals(listOf("o-1"), desk.refunds)
    }
}
