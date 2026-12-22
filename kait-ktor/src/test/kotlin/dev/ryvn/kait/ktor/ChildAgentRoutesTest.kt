@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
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
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Refund(val order: String)

/** A support agent that hands refunds to a child agent, whose refund needs a manager. */
private class SupportDesk {
    val refunds = CopyOnWriteArrayList<String>()
    private val store = InMemoryExecutionStore()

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
                    approvers = { approval, by -> by.startsWith("manager-") && by != approval.binding.principal },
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
        childAgent("refunds", refunder, "Refunds an order") { _, _ -> ToolDecision.Allow }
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
