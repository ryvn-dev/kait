@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.basicAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
data class WeatherInput(val city: String)

data class ChatContext(val userId: String)

class KaitKtorTest {

    private fun Application.chatModule(
        agent: SimpleAgent,
        heartbeat: kotlin.time.Duration? = null,
    ) {
        install(Kait) {
            this.agent = agent
            principalId = { call -> call.request.headers["X-User"] }
            heartbeatInterval = heartbeat
        }
        routing { kaitAgent("/chat") }
    }

    private suspend fun ApplicationTestBuilder.postChat(
        body: String,
        user: String? = "alice",
        path: String = "/chat",
    ): HttpResponse = client.post(path) {
        contentType(ContentType.Application.Json)
        if (user != null) header("X-User", user)
        setBody(body)
    }

    @Test
    fun `json invoke returns text finish reason and usage`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.scripted("Hello from Kait.")
                    maxRetries = 0
                },
            )
        }
        val response = postChat("""{"message":"Hi"}""")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType().toString().startsWith("application/json"))
        val body = response.bodyAsText()
        assertTrue(body.contains(""""text":"Hello from Kait."""), body)
        assertTrue(body.contains(""""finishReason":"STOP""""), body)
        assertTrue(body.contains(""""inputTokens":10"""), body)
        assertTrue(body.contains(""""outputTokens":5"""), body)
    }

    @Test
    fun `json invoke returns the id of the run that answered`() = testApplication {
        var answeredBy = ""
        application {
            chatModule(
                createAgent {
                    model = FakeModel.scripted("Hello from Kait.")
                    maxRetries = 0
                    middleware {
                        wrapModelCall { request, handler ->
                            answeredBy = currentCoroutineContext()[KaitRun]!!.runId
                            handler(request)
                        }
                    }
                },
            )
        }
        val body = postChat("""{"message":"Hi"}""").bodyAsText()
        assertTrue(answeredBy.isNotBlank())
        assertTrue(body.contains(""""runId":"$answeredBy""""), body)
        assertTrue(body.contains(""""eventId":"","sequence":0"""), body)
    }

    @Test
    fun `truncated reply surfaces LENGTH finish reason`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.Reply("partial", finishReason = FinishReason.Length),
                    )
                    maxRetries = 0
                },
            )
        }
        val body = postChat("""{"message":"Hi"}""").bodyAsText()
        assertTrue(body.contains(""""finishReason":"LENGTH""""), body)
    }

    @Test
    fun `same conversation id is isolated per authenticated principal`() = testApplication {
        val echoHistory = FakeModel { request ->
            val users = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
            ModelResponse(Message.Assistant(users))
        }
        application {
            install(Authentication) {
                basic {
                    realm = "kait-test"
                    validate { credentials ->
                        if (credentials.password == "secret") {
                            UserIdPrincipal(credentials.name)
                        } else {
                            null
                        }
                    }
                }
            }
            install(Kait) {
                agent = createAgent {
                    model = echoHistory
                    checkpointer = InMemoryCheckpointer()
                    maxRetries = 0
                }
                principalId = { call -> call.principal<UserIdPrincipal>()?.name }
            }
            routing {
                authenticate {
                    kaitAgent("/chat")
                }
            }
        }
        suspend fun chat(user: String, message: String): HttpResponse = client.post("/chat") {
            contentType(ContentType.Application.Json)
            basicAuth(user, "secret")
            setBody("""{"message":"$message","conversationId":"shared"}""")
        }
        assertTrue(chat("alice", "alice-first").bodyAsText().contains("alice-first"))
        val bobFirst = chat("bob", "bob-first").bodyAsText()
        assertTrue(bobFirst.contains("bob-first"), bobFirst)
        assertTrue(!bobFirst.contains("alice-first"), bobFirst)
        val aliceSecond = chat("alice", "alice-second").bodyAsText()
        assertTrue(aliceSecond.contains("alice-first|alice-second"), aliceSecond)
        assertTrue(!aliceSecond.contains("bob-first"), aliceSecond)
        val unauthenticated = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"hi","conversationId":"shared"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
    }

    @Test
    fun `missing principal returns structured 401`() = testApplication {
        application {
            chatModule(createAgent { model = FakeModel.scripted("hi") })
        }
        val response = postChat("""{"message":"Hi"}""", user = null)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains(""""type":"unauthorized""""), body)
        assertTrue(body.contains(""""retryable":false"""), body)
    }

    @Test
    fun `bad requests return structured 400`() = testApplication {
        application {
            chatModule(createAgent { model = FakeModel.scripted("hi") })
        }
        for (body in listOf(
            """{"message":"  "}""",
            """not json""",
            """{"message":"hi","conversationId":"${"x".repeat(129)}"}""",
        )) {
            val response = postChat(body)
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertTrue(response.bodyAsText().contains(""""type":"bad_request""""), body)
        }
        val malformed = postChat("""not json""").bodyAsText()
        assertTrue(malformed.contains("conversationId"), malformed)
    }

    @Test
    fun `provider failure returns structured 502 and rate limit 429`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.error(ProviderException(503, "provider down")),
                        FakeStep.error(RateLimitException()),
                    )
                    maxRetries = 0
                },
            )
        }
        val provider = postChat("""{"message":"Hi"}""")
        assertEquals(HttpStatusCode.BadGateway, provider.status)
        val providerBody = provider.bodyAsText()
        assertTrue(providerBody.contains(""""type":"provider_error""""), providerBody)
        assertTrue(providerBody.contains(""""retryable":true"""), providerBody)
        assertTrue(!providerBody.contains("provider down"), providerBody)
        val limited = postChat("""{"message":"Hi"}""")
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue(limited.bodyAsText().contains(""""type":"rate_limited""""))
        assertNull(limited.headers[HttpHeaders.RetryAfter])
    }

    @Test
    fun `a model cut off by its own time limit is answered with a structured error on both routes`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel { withTimeout(20) { delay(60_000) }; error("unreachable") }
                    maxRetries = 0
                },
            )
        }
        val json = postChat("""{"message":"Hi"}""")
        assertEquals(HttpStatusCode.InternalServerError, json.status)
        assertTrue(json.bodyAsText().contains(""""retryable":false"""), json.bodyAsText())
        val streamed = postChat("""{"message":"Hi"}""", path = "/chat/stream").bodyAsText()
        assertTrue(streamed.contains("event: error"), streamed)
    }

    @Test
    fun `timeout returns structured 504`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel {
                        delay(500)
                        ModelResponse(Message.Assistant("late"))
                    }
                    maxRetries = 0
                    timeout = 50.milliseconds
                },
            )
        }
        val response = postChat("""{"message":"Hi"}""")
        assertEquals(HttpStatusCode.GatewayTimeout, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains(""""type":"timeout""""), body)
        assertTrue(body.contains(""""retryable":true"""), body)
    }

    @Test
    fun `sse streams tool and token events in order`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.toolCall(
                            "get_weather",
                            buildJsonObject { put("city", "Taipei") },
                        ),
                        FakeStep.Reply("Sunny in Taipei.", chunks = listOf("Sunny", " in Taipei.")),
                    )
                    maxRetries = 0
                    tools {
                        readTool<WeatherInput>("get_weather", "Get weather") { input ->
                            "Sunny in ${input.city}"
                        }
                    }
                },
            )
        }
        val response = postChat("""{"message":"Weather?"}""", path = "/chat/stream")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType().toString().startsWith("text/event-stream"))
        val body = response.bodyAsText()
        val events = body.lineSequence()
            .filter { it.startsWith("event: ") }
            .map { it.removePrefix("event: ") }
            .toList()
        assertEquals(
            listOf("tool_started", "tool_finished", "token", "token", "completed"),
            events,
            body,
        )
        assertTrue(body.contains(""""name":"get_weather""""), body)
        assertTrue(body.contains(""""text":"Sunny in Taipei."""), body)
        assertTrue(body.contains(""""finishReason":"STOP""""), body)
    }

    @Test
    fun `sse with accepted text only sends no rejected text`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.scripted("bad answer", "good answer")
                    maxRetries = 0
                    streamOnlyAcceptedText = true
                    middleware {
                        afterModel { state ->
                            val answer = state.messages.lastOrNull()
                                as? dev.ryvn.kait.Message.Assistant
                            if (answer?.text == "bad answer") reask("again")
                            state
                        }
                    }
                },
            )
        }
        val body = postChat("""{"message":"Hi"}""", path = "/chat/stream").bodyAsText()
        assertTrue(!body.contains("bad answer"), body)
        assertTrue(body.contains("good answer"), body)
        assertTrue(body.contains("event: completed"), body)
    }

    @Test
    fun `sse at the reask bound ends with answer_rejected error`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.scripted("bad", "bad", "bad")
                    maxRetries = 0
                    streamOnlyAcceptedText = true
                    middleware {
                        afterModel { state -> reask("no") }
                    }
                },
            )
        }
        val body = postChat("""{"message":"Hi"}""", path = "/chat/stream").bodyAsText()
        assertTrue(body.contains("event: error"), body)
        assertTrue(body.contains("answer_rejected"), body)
        assertTrue(body.contains("KAIT-E121"), body)
    }

    @Test
    fun `sse provider failure ends with terminal error event`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.error(ProviderException(503, "provider down")),
                    )
                    maxRetries = 0
                },
            )
        }
        val response = postChat("""{"message":"Hi"}""", path = "/chat/stream")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("event: error"), body)
        assertTrue(body.contains(""""type":"provider_error""""), body)
        assertTrue(body.contains(""""retryable":true"""), body)
        assertTrue(!body.contains("event: completed"), body)
    }

    @Test
    fun `sse mid-stream failure keeps tokens then error event`() = testApplication {
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                throw ProviderException(503, "provider down")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                emit(ModelChunk(textDelta = "partial"))
                throw ProviderException(503, "provider down")
            }
        }
        application {
            chatModule(
                createAgent {
                    this.model = model
                    maxRetries = 0
                },
            )
        }
        val body = postChat("""{"message":"Hi"}""", path = "/chat/stream").bodyAsText()
        assertTrue(body.indexOf("event: token") in 0 until body.indexOf("event: error"), body)
        assertTrue(body.contains("partial"), body)
        assertTrue(!body.contains("event: completed"), body)
    }

    @Test
    fun `sse sends heartbeat comments while waiting`() = testApplication {
        application {
            chatModule(
                createAgent {
                    model = FakeModel {
                        delay(180)
                        ModelResponse(Message.Assistant("slow hello"))
                    }
                    maxRetries = 0
                },
                heartbeat = 20.milliseconds,
            )
        }
        val body = postChat("""{"message":"Hi"}""", path = "/chat/stream").bodyAsText()
        assertTrue(body.contains(": heartbeat"), body)
        assertTrue(body.indexOf(": heartbeat") < body.indexOf("event: completed"), body)
    }

    @Test
    fun `typed context agent resolves context from the call`() = testApplication {
        val seen = mutableListOf<String>()
        val agent = createAgent<ChatContext> {
            model = FakeModel.scripted("hello")
            maxRetries = 0
            middleware {
                beforeAgent { state, context ->
                    seen += context.userId
                    state
                }
            }
        }
        application {
            install(Kait) {
                agentWithContext(agent) { call ->
                    ChatContext(call.request.headers["X-User"] ?: "missing")
                }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
        assertEquals(HttpStatusCode.OK, postChat("""{"message":"Hi"}""").status)
        assertEquals(listOf("alice"), seen)
    }

    @Test
    fun `KaitConfig agent reads only a plain agent and the last setting wins`() {
        val plain = createAgent { model = FakeModel.scripted("plain") }
        val typed = createAgent<ChatContext> { model = FakeModel.scripted("typed") }
        val config = KaitConfig()
        assertNull(config.agent)
        config.agent = plain
        assertEquals(plain, config.agent)
        config.agentWithContext(typed) { ChatContext("alice") }
        assertNull(config.agent)
        config.agent = plain
        assertEquals(plain, config.agent)
    }

    @Test
    fun `explicit route overloads serve simple and typed agents`() = testApplication {
        val seen = mutableListOf<String>()
        val simple = createAgent {
            model = FakeModel.scripted("simple hello")
            maxRetries = 0
        }
        val typed = createAgent<ChatContext> {
            model = FakeModel.scripted("typed hello")
            maxRetries = 0
            middleware {
                beforeAgent { state, context ->
                    seen += context.userId
                    state
                }
            }
        }
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing {
                kaitAgent(simple, path = "/simple")
                kaitAgent(
                    typed,
                    context = { call -> ChatContext(call.request.headers["X-User"] ?: "missing") },
                    path = "/typed",
                )
            }
        }
        assertTrue(
            postChat("""{"message":"Hi"}""", path = "/simple").bodyAsText()
                .contains("simple hello"),
        )
        assertTrue(
            postChat("""{"message":"Hi"}""", path = "/typed").bodyAsText()
                .contains("typed hello"),
        )
        assertEquals(listOf("alice"), seen)
    }

    @Test
    fun `anonymous access requires explicit opt-in`() = testApplication {
        application {
            install(Kait) {
                agent = createAgent {
                    model = FakeModel.scripted("anonymous hello")
                    maxRetries = 0
                }
                allowAnonymous = true
            }
            routing { kaitAgent("/chat") }
        }
        val response = postChat("""{"message":"Hi"}""", user = null)
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("anonymous hello"))
    }

    @Test
    fun `anonymous namespace cannot collide with a principal named anonymous`() = testApplication {
        val model = FakeModel.scripted("first", "second")
        application {
            install(Kait) {
                agent = createAgent {
                    this.model = model
                    checkpointer = InMemoryCheckpointer()
                    maxRetries = 0
                }
                principalId = { call -> call.request.headers["X-User"] }
                allowAnonymous = true
            }
            routing { kaitAgent("/chat") }
        }
        postChat("""{"message":"secret first","conversationId":"shared"}""", user = null)
        postChat("""{"message":"hello","conversationId":"shared"}""", user = "anonymous")
        val secondRequest = model.requests[1].messages.joinToString { it.toString() }
        assertTrue("secret first" !in secondRequest, secondRequest)
    }

    @Test
    fun `misconfiguration errors name the fix`() = testApplication {
        application {
            val noPlugin = assertFailsWith<KaitConfigurationException> {
                routing { kaitAgent("/chat") }
            }
            assertTrue(noPlugin.message!!.contains("install(Kait)"), noPlugin.message)
            install(Kait) {
                agent = createAgent { model = FakeModel.scripted("hi") }
            }
            val noPrincipal = assertFailsWith<KaitConfigurationException> {
                routing { kaitAgent("/chat") }
            }
            assertTrue(noPrincipal.message!!.contains("principalId"), noPrincipal.message)
            assertTrue(noPrincipal.message!!.contains("allowAnonymous"), noPrincipal.message)
        }
    }

    @Test
    fun `route without an agent names the fix`() = testApplication {
        application {
            install(Kait) {
                principalId = { "alice" }
            }
            val error = assertFailsWith<KaitConfigurationException> {
                routing { kaitAgent("/chat") }
            }
            assertTrue(error.message!!.contains("agentWithContext"), error.message)
        }
    }

    @Test
    fun `thread ids cannot collide across principals`() {
        assertTrue(conversationIdFor("a:b", "c") != conversationIdFor("a", "b:c"))
        assertNull(conversationIdFor("alice", null))
        assertTrue(conversationIdFor("alice", "shared") != conversationIdFor("bob", "shared"))
        for (blank in listOf("", " ", "\t")) {
            val error = assertFailsWith<IllegalArgumentException> {
                conversationIdFor(blank, "shared")
            }
            assertTrue("principalId" in error.message!!, error.message)
        }
    }

    @Test
    fun `a null or blank conversation id is stateless and never maps to a shared default history`() {
        for (stateless in listOf(null, "", " ", "\t")) {
            assertNull(conversationIdFor("alice", stateless), "conversation id '$stateless'")
        }
        val named = conversationIdFor("alice", "default")
        assertEquals("kait:5:alice:default", named)
        assertTrue(named != conversationIdFor("bob", "default"))
    }

    @Test
    fun `write failure cancels a running tool`() = runBlocking {
        val toolCancelled = AtomicBoolean(false)
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("slow_tool", buildJsonObject { put("city", "Taipei") }),
            )
            maxRetries = 0
            timeout = 30.seconds
            tools {
                readTool<WeatherInput>("slow_tool", "Slow tool") {
                    try {
                        delay(10_000)
                        "done"
                    } catch (e: CancellationException) {
                        toolCancelled.set(true)
                        throw e
                    }
                }
            }
        }
        withTimeout(5_000) {
            assertFailsWith<IOException> {
                writeAgentSse(agent.stream("Hi"), 10.milliseconds) { chunk ->
                    if (chunk.contains(": heartbeat")) throw IOException("client disconnected")
                }
            }
        }
        assertTrue(toolCancelled.get())
    }

    @Test
    fun `write failure cancels the model stream`() = runBlocking {
        val modelCancelled = AtomicBoolean(false)
        val flow = flow<AgentEvent> {
            try {
                emit(AgentEvent.Token("first"))
                delay(10_000)
            } catch (e: CancellationException) {
                modelCancelled.set(true)
                throw e
            }
        }
        withTimeout(5_000) {
            assertFailsWith<IOException> {
                writeAgentSse(flow, 10.milliseconds) { chunk ->
                    if (chunk.contains(": heartbeat")) throw IOException("client disconnected")
                }
            }
        }
        assertTrue(modelCancelled.get())
    }
}
