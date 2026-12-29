@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

// region structured-output-route
@Serializable
data class Order(val id: Int, val status: String)

fun Route.orderLookup(agent: SimpleAgent) {
    kaitStructuredOutput(agent, StructuredOutput(Order.serializer()), path = "/orders/lookup")
}
// endregion

@Serializable
internal data class StructuredOrder(val id: Int, val status: String)

@Serializable
internal data class RefundInput(val order: Int)

internal val orders = StructuredOutput(StructuredOrder.serializer()) { if (it.id > 0) null else "id must be positive" }

internal const val SHIPPED = """{"id":7,"status":"shipped"}"""

private object ExplodingOrderSerializer : KSerializer<StructuredOrder> {
    override val descriptor = StructuredOrder.serializer().descriptor

    override fun deserialize(decoder: Decoder): StructuredOrder = StructuredOrder.serializer().deserialize(decoder)

    override fun serialize(encoder: Encoder, value: StructuredOrder): Unit =
        throw SerializationException("serializer exploded on order ${value.id}")
}

internal class CountingCheckpointer : Checkpointer {
    val saves = AtomicInteger()
    private val history = ConcurrentHashMap<String, List<Message>>()

    override suspend fun load(conversationId: String): List<Message> = history[conversationId].orEmpty()

    override suspend fun save(conversationId: String, messages: List<Message>) {
        saves.incrementAndGet()
        history[conversationId] = messages
    }

    override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins
}

class StructuredOutputRouteTest {
    private fun ApplicationTestBuilder.serve(route: Route.() -> Unit) {
        application {
            install(Kait) { principalId = { call -> call.request.headers["X-User"] } }
            routing { route() }
        }
    }

    private suspend fun ApplicationTestBuilder.ask(
        body: Any = """{"message":"Find order 7"}""",
        path: String = "/structured-output",
        user: String? = "alice",
        json: Boolean = true,
    ): HttpResponse = client.post(path) {
        contentType(if (json) ContentType.Application.Json else ContentType.Text.Plain)
        user?.let { header("X-User", it) }
        setBody(body)
    }

    private fun errorOf(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject

    @Test
    fun `typed round trip answers the registered type with its run id and reported usage and no text`() = testApplication {
        val model = FakeModel.ofSteps(
            FakeStep.Reply(SHIPPED, usage = Usage(12, 3)),
            FakeStep.Reply(SHIPPED, usage = Usage()),
        )
        serve { orderLookup(createAgent { this.model = model }) }

        val reported = ask("""{"message":"Find order 7","schema":{"type":"string"},"serializer":"String"}""", path = "/orders/lookup")
        val body = reported.bodyAsText()
        val runId = Json.parseToJsonElement(body).jsonObject.getValue("runId").jsonPrimitive.content
        val unreported = ask(path = "/orders/lookup").bodyAsText()

        assertEquals(HttpStatusCode.OK, reported.status)
        assertTrue(runId.isNotBlank(), body)
        assertEquals("""{"value":$SHIPPED,"runId":"$runId","usage":{"inputTokens":12,"outputTokens":3}}""", body)
        assertEquals(ContentType.Application.Json, reported.contentType()?.withoutParameters())
        assertEquals("no-store", reported.headers[HttpHeaders.CacheControl])
        assertEquals(setOf("value", "runId"), Json.parseToJsonElement(unreported).jsonObject.keys, unreported)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `an invalid reply is repaired inside the run and answered once with one history save`() = testApplication {
        val model = FakeModel.ofSteps(FakeStep.reply("order seven is shipped"), FakeStep.reply(SHIPPED))
        val checkpointer = CountingCheckpointer()
        serve {
            kaitStructuredOutput(
                createAgent {
                    this.model = model
                    this.checkpointer = checkpointer
                },
                orders,
            )
        }

        val response = ask("""{"message":"Find order 7","conversationId":"c1"}""")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(SHIPPED, Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("value").toString())
        assertEquals(2, model.requests.size)
        assertEquals(1, checkpointer.saves.get())
    }

    @Test
    fun `a rejected request, a missing identity or a failing context resolver never reaches the model`() = testApplication {
        val model = FakeModel.scripted(SHIPPED)
        val agent = createAgent<String> { this.model = model }
        serve {
            kaitStructuredOutput(agent, orders, context = { call -> call.request.headers["X-Tenant"] ?: error("no tenant") })
        }

        val cases = listOf(
            ask("""{"message":""}""", user = "alice") to (HttpStatusCode.BadRequest to "bad_request"),
            ask("""{"text":"Find order 7"}""") to (HttpStatusCode.BadRequest to "bad_request"),
            ask(json = false) to (HttpStatusCode.UnsupportedMediaType to "unsupported_media_type"),
            ask(user = null) to (HttpStatusCode.Unauthorized to "unauthorized"),
            ask() to (HttpStatusCode.InternalServerError to "internal_error"),
        )

        for ((response, expected) in cases) {
            val body = response.bodyAsText()
            assertEquals(expected.first, response.status, body)
            assertEquals(expected.second, errorOf(body).getValue("type").jsonPrimitive.content, body)
            assertFalse(errorOf(body).getValue("retryable").jsonPrimitive.boolean, body)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        }
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a reply that stays invalid after its repairs is 502 E105 without the model text`() = testApplication {
        val canary = "CANARY-41f7 the order belongs to a private customer"
        val model = FakeModel { ModelResponse(Message.Assistant(canary), Usage(1, 1), FinishReason.Stop) }
        serve { kaitStructuredOutput(createAgent { this.model = model }, orders) }

        val response = ask()
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("structured_output", errorOf(body).getValue("type").jsonPrimitive.content)
        assertEquals("KAIT-E105", errorOf(body).getValue("code").jsonPrimitive.content)
        assertFalse(errorOf(body).getValue("retryable").jsonPrimitive.boolean)
        assertFalse("CANARY" in body, body)
        assertFalse("private customer" in body, body)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `a timeout or a failing serializer after a write ran is never retryable and runs nothing twice`() = testApplication {
        val refunds = AtomicInteger()
        val modelCalls = AtomicInteger()
        fun refundingAgent(output: suspend () -> ModelResponse) = createAgent {
            model = FakeModel {
                if (modelCalls.incrementAndGet() % 2 == 1) {
                    ModelResponse(
                        Message.Assistant("", listOf(ToolCall("call_1", "refund", buildJsonObject { put("order", 7) }))),
                        Usage(1, 1),
                        FinishReason.ToolCalls,
                    )
                } else {
                    output()
                }
            }
            maxRetries = 0
            timeout = 300.milliseconds
            tools {
                writeTool<RefundInput>("refund", "Refund an order", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    refunds.incrementAndGet()
                    "refunded"
                }
            }
        }
        serve {
            kaitStructuredOutput(
                refundingAgent {
                    delay(10_000)
                    ModelResponse(Message.Assistant(SHIPPED))
                },
                orders,
                path = "/slow",
            )
            kaitStructuredOutput(
                refundingAgent { ModelResponse(Message.Assistant(SHIPPED)) },
                StructuredOutput(ExplodingOrderSerializer),
                path = "/exploding",
            )
        }

        val timedOut = ask(path = "/slow")
        val timeout = errorOf(timedOut.bodyAsText())
        assertEquals(HttpStatusCode.GatewayTimeout, timedOut.status)
        assertEquals("KAIT-E103", timeout.getValue("code").jsonPrimitive.content)
        assertFalse(timeout.getValue("retryable").jsonPrimitive.boolean)
        assertTrue("A write tool already ran" in timeout.getValue("message").jsonPrimitive.content, timeout.toString())
        assertEquals(1, refunds.get())
        assertEquals(2, modelCalls.get())

        val exploded = ask(path = "/exploding")
        val body = exploded.bodyAsText()
        assertEquals(HttpStatusCode.InternalServerError, exploded.status)
        assertEquals("internal_error", errorOf(body).getValue("type").jsonPrimitive.content)
        assertFalse(errorOf(body).getValue("retryable").jsonPrimitive.boolean)
        assertFalse("exploded" in body, body)
        assertEquals(2, refunds.get())
        assertEquals(4, modelCalls.get())
    }

    @Test
    fun `a write that ran past toolCallTimeout is 409 unknown_outcome, never retryable and called once`() = testApplication {
        val refunds = AtomicInteger()
        val model = FakeModel.ofSteps(FakeStep.toolCall("refund", buildJsonObject { put("order", 7) }), FakeStep.reply(SHIPPED))
        val agent = createAgent {
            this.model = model
            toolCallTimeout = 20.milliseconds
            throwOnToolError = true
            tools {
                writeTool<RefundInput>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "refund-${input.order}" },
                ) { _, _, _ ->
                    refunds.incrementAndGet()
                    awaitCancellation()
                }
            }
        }
        serve { kaitStructuredOutput(agent, orders) }

        val response = ask("""{"message":"Refund order 7"}""")
        val error = errorOf(response.bodyAsText())

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("unknown_outcome", error.getValue("type").jsonPrimitive.content)
        assertEquals("KAIT-E123", error.getValue("code").jsonPrimitive.content)
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean)
        assertEquals(1, refunds.get())
        assertEquals(1, model.requests.size)
    }

    private enum class Await { Identify, Receive, Context, Invoke, Repair, Send }

    @Test
    fun `a disconnect while identifying, receiving, resolving, invoking, repairing or sending cancels the run and sends nothing`() {
        for (at in Await.entries) disconnectAt(at)
    }

    private fun disconnectAt(at: Await) = testApplication {
        val reached = CompletableDeferred<Job>()
        val cancelled = CompletableDeferred<Unit>()
        val sent = AtomicInteger()
        val modelCalls = AtomicInteger()
        val handler = AtomicReference<Job>()

        suspend fun holdAt(point: Await) {
            if (point != at) return
            reached.complete(currentCoroutineContext().job)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
        }

        val unfinishedBody = object : ByteReadChannel by ByteChannel() {
            override suspend fun awaitContent(min: Int): Boolean {
                holdAt(Await.Receive)
                error("unreachable")
            }
        }
        val sendingOrders = StructuredOutput(object : KSerializer<StructuredOrder> {
            override val descriptor = StructuredOrder.serializer().descriptor

            override fun deserialize(decoder: Decoder) = StructuredOrder.serializer().deserialize(decoder)

            override fun serialize(encoder: Encoder, value: StructuredOrder) {
                if (at == Await.Send) {
                    handler.get().cancel()
                    cancelled.complete(Unit)
                }
                StructuredOrder.serializer().serialize(encoder, value)
            }
        })
        val agent = createAgent<String> {
            model = FakeModel {
                if (modelCalls.incrementAndGet() == 1) {
                    holdAt(Await.Invoke)
                    ModelResponse(Message.Assistant("not an order"))
                } else {
                    holdAt(Await.Repair)
                    ModelResponse(Message.Assistant(SHIPPED))
                }
            }
            maxRetries = 0
        }
        application {
            install(createApplicationPlugin("SentResponses") { on(ResponseSent) { sent.incrementAndGet() } })
            install(Kait) {
                principalId = {
                    holdAt(Await.Identify)
                    "alice"
                }
            }
            routing {
                kaitStructuredOutput(
                    agent,
                    sendingOrders,
                    context = {
                        handler.set(currentCoroutineContext().job)
                        if (at == Await.Send) reached.complete(handler.get())
                        holdAt(Await.Context)
                        "tenant"
                    },
                )
            }
        }
        startApplication()

        coroutineScope {
            val request = launch {
                val answered = runCatching { if (at == Await.Receive) ask(unfinishedBody) else ask() }.isSuccess
                assertTrue(!answered || at == Await.Send, "the client got an answer after it disconnected at $at")
            }
            withTimeout(5_000) { reached.await() }
            if (at != Await.Send) request.cancel()
            withTimeout(5_000) { cancelled.await() }
            request.join()
        }
        withTimeout(5_000) { listOfNotNull(reached.await(), handler.get()).joinAll() }

        assertEquals(0, sent.get(), "a response was sent after a disconnect at $at")
        assertEquals(at > Await.Receive, handler.get() != null, "the context was resolved before a disconnect at $at")
        assertEquals(0, handler.get()?.children.orEmpty().count { it.isActive }, "jobs left active by a disconnect at $at")
        val expectedCalls = when (at) {
            Await.Identify, Await.Receive, Await.Context -> 0
            Await.Invoke -> 1
            Await.Repair, Await.Send -> 2
        }
        assertEquals(expectedCalls, modelCalls.get(), "model calls after a disconnect at $at")
    }

    @Test
    fun `a repeated request after a lost response is a new run and the business key keeps one effect`() = testApplication {
        val applied = ConcurrentHashMap.newKeySet<String>()
        val handlerCalls = AtomicInteger()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("refund", buildJsonObject { put("order", 7) }),
            FakeStep.reply(SHIPPED),
            FakeStep.toolCall("refund", buildJsonObject { put("order", 7) }),
            FakeStep.reply(SHIPPED),
        )
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<RefundInput>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "refund-${input.order}" },
                ) { _, _, key ->
                    handlerCalls.incrementAndGet()
                    if (applied.add(key)) "refunded" else "already refunded"
                }
            }
        }
        serve { kaitStructuredOutput(agent, orders) }

        val lost = ask("""{"message":"Refund order 7"}""").bodyAsText()
        val repeated = ask("""{"message":"Refund order 7"}""")

        assertEquals(HttpStatusCode.OK, repeated.status)
        val firstRun = Json.parseToJsonElement(lost).jsonObject.getValue("runId").jsonPrimitive.content
        val secondRun = Json.parseToJsonElement(repeated.bodyAsText()).jsonObject.getValue("runId").jsonPrimitive.content
        assertNotEquals(firstRun, secondRun)
        assertEquals(2, handlerCalls.get())
        assertEquals(setOf("refund-7"), applied)
        assertEquals(4, model.requests.size)
    }

    @Test
    fun `registration without the plugin, without a principal resolver or with a bad path is KAIT-E226`() {
        val failures = mutableListOf<Pair<Throwable?, String>>()
        testApplication {
            application {
                val agent = createAgent { model = FakeModel.scripted(SHIPPED) }
                val typed = createAgent<String> { model = FakeModel.scripted(SHIPPED) }
                failures += runCatching { routing { kaitStructuredOutput(agent, orders) } }.exceptionOrNull() to "install(Kait)"
                install(Kait) { }
                failures += runCatching {
                    routing { kaitStructuredOutput(typed, orders, context = { "t" }) }
                }.exceptionOrNull() to "principalId"
            }
            startApplication()
        }
        testApplication {
            application {
                install(Kait) { allowAnonymous = true }
                val agent = createAgent { model = FakeModel.scripted(SHIPPED) }
                for (path in listOf("structured-output", "/structured output", "/orders?id=7")) {
                    failures += runCatching { routing { kaitStructuredOutput(agent, orders, path = path) } }
                        .exceptionOrNull() to "\"/structured-output\""
                }
            }
            startApplication()
        }

        assertEquals(5, failures.size)
        for ((error, fix) in failures) {
            val coded = assertIs<KaitConfigurationException>(error, error.toString())
            assertEquals("KAIT-E226", coded.code)
            assertTrue(fix in coded.message.orEmpty(), coded.message)
        }
    }
}
