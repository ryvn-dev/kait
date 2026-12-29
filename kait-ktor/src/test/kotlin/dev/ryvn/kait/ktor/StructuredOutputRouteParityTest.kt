@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.invokeStructuredOutput
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

private const val DELAYED = """{"id":8,"status":"delayed"}"""

/** A structured request against the same call made in process: its context, its history and what neither can do. */
class StructuredOutputRouteParityTest {
    private fun ApplicationTestBuilder.serve(route: Route.() -> Unit) {
        application {
            install(Kait) { principalId = { call -> call.request.headers["X-User"] } }
            routing { route() }
        }
    }

    private suspend fun ApplicationTestBuilder.ask(body: String, path: String = "/structured-output"): HttpResponse = client.post(path) {
        contentType(ContentType.Application.Json)
        header("X-User", "alice")
        setBody(body)
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun `a typed agent runs once with the resolved context and answers in the simple agent's envelope`() = testApplication {
        val contexts = CopyOnWriteArrayList<Any>()
        val resolved = AtomicInteger()
        val simple = createAgent {
            model = FakeModel.scripted(SHIPPED)
            middleware { beforeAgent { state, context -> contexts += context; state } }
        }
        val typed = createAgent<String> {
            model = FakeModel.scripted(SHIPPED)
            middleware { beforeAgent { state, context -> contexts += context; state } }
        }
        serve {
            kaitStructuredOutput(simple, orders, path = "/simple")
            kaitStructuredOutput(
                typed,
                orders,
                context = { call ->
                    resolved.incrementAndGet()
                    "tenant of ${call.request.headers["X-User"]}"
                },
                path = "/typed",
            )
        }

        val (simpleAnswer, typedAnswer) = listOf("/simple", "/typed").map { path ->
            val response = ask("""{"message":"Find order 7"}""", path)
            assertEquals(HttpStatusCode.OK, response.status, path)
            response.json()
        }

        assertEquals(listOf(Unit, "tenant of alice"), contexts.toList())
        assertEquals(1, resolved.get())
        assertEquals(setOf("value", "runId", "usage"), typedAnswer.keys)
        assertEquals(simpleAnswer - "runId", typedAnswer - "runId")
        assertNotEquals(simpleAnswer.text("runId"), typedAnswer.text("runId"))
    }

    @Test
    fun `a request continues a stored conversation as the call in process does and stores no run of its own`() = testApplication {
        val conversation = conversationIdFor("alice", "c1")!!
        val model = FakeModel.scripted(SHIPPED, DELAYED)
        val store = InMemoryExecutionStore()
        val overHttp = CountingCheckpointer()
        val inProcess = CountingCheckpointer()
        val served = createAgent {
            this.model = model
            checkpointer = overHttp
            executionStore = store
        }
        val modelInProcess = FakeModel.scripted(SHIPPED, DELAYED)
        val called = createAgent {
            this.model = modelInProcess
            checkpointer = inProcess
        }
        for (message in listOf("Find order 7", "Find order 8")) called.invokeStructuredOutput(message, Unit, orders, conversation)
        served.invokeStructuredOutput("Find order 7", Unit, orders, conversation)
        val before = overHttp.load(conversation)
        serve { kaitStructuredOutput(served, orders) }

        val response = ask("""{"message":"Find order 8","conversationId":"c1"}""")
        val answer = response.json()

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(DELAYED, answer.getValue("value").toString())
        assertEquals(before + Message.User("Find order 8"), model.requests.last().messages.filter { it !is Message.System })
        assertEquals(modelInProcess.requests.map { it.messages }, model.requests.map { it.messages })
        assertEquals(before + Message.User("Find order 8") + Message.Assistant(DELAYED), overHttp.load(conversation))
        assertEquals(inProcess.load(conversation), overHttp.load(conversation))
        assertEquals(2, overHttp.saves.get())
        assertNull(store.loadRun(answer.text("runId")))
    }

    @Test
    fun `a tool that needs a person's approval is refused without running or saving anything`() = testApplication {
        val refunds = AtomicInteger()
        val model = FakeModel.ofSteps(FakeStep.toolCall("refund", buildJsonObject { put("order", 7) }), FakeStep.reply(SHIPPED))
        val checkpointer = CountingCheckpointer()
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            executionStore = InMemoryExecutionStore()
            tools {
                writeTool<RefundInput>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "refund-${input.order}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" },
                        tenant = { _, _ -> "shop" },
                        domainVersion = { _, _ -> "orders@1" },
                        approvers = { _, by -> by == "manager" },
                        expiresIn = 30.minutes,
                    ),
                ) { _, _, _ ->
                    refunds.incrementAndGet()
                    "refunded"
                }
            }
        }
        serve { kaitStructuredOutput(agent, orders) }

        val response = ask("""{"message":"Refund order 7","conversationId":"c1"}""")
        val error = response.json().getValue("error").jsonObject

        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals("configuration_error", error.text("type"))
        assertEquals("KAIT-E135", error.text("code"))
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean)
        assertEquals(0, refunds.get())
        assertEquals(1, model.requests.size)
        assertEquals(0, checkpointer.saves.get())
    }
}
