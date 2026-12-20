@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi

import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// region support-routes
@Serializable
data class Ticket(val category: String, val urgent: Boolean)

fun Route.supportRoutes(agent: SimpleAgent) {
    post("/support/classify") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        try {
            val ticket = agent.invoke<Ticket>(
                request.message,
                conversationIdFor(user, request.conversationId),
            )
            call.respondText(Json.encodeToString(ticket), ContentType.Application.Json)
        } catch (e: KaitException) {
            val (status, body) = kaitHttpError(e)
            call.respondText(Json.encodeToString(body), ContentType.Application.Json, status)
        }
    }
    post("/support/stream") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        val events = agent.stream(request.message, conversationIdFor(user, request.conversationId))
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            writeAgentSse(events) { chunk ->
                writeStringUtf8(chunk)
                flush()
            }
        }
    }
}
// endregion

class ReadmeKtorExampleTest {

    private fun AuthenticationConfig.testBasic() {
        basic {
            realm = "kait"
            validate { credentials ->
                if (credentials.password == "secret") {
                    UserIdPrincipal(credentials.name)
                } else {
                    null
                }
            }
        }
    }

    private fun Application.module() {
        install(Authentication) { testBasic() }
        install(Kait) {
            agent = createAgent {
                model = FakeModel.scripted("Hello from Kait.", "Streaming hello.")
                systemPrompt = "You are a helpful assistant."
                checkpointer = InMemoryCheckpointer()
            }
            principalId = { call -> call.principal<UserIdPrincipal>()?.name }
        }
        routing {
            authenticate {
                kaitAgent("/chat")
            }
        }
    }

    @Test
    fun `readme ktor example`() = testApplication {
        application { module() }
        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            basicAuth("alice", "secret")
            setBody("""{"message":"Hi","conversationId":"support-1"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("Hello from Kait."))
        val stream = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            basicAuth("alice", "secret")
            setBody("""{"message":"Hi again","conversationId":"support-1"}""")
        }
        assertEquals(HttpStatusCode.OK, stream.status)
        assertTrue(stream.bodyAsText().contains("event: completed"))
    }

    @Test
    fun `readme custom route example`() = testApplication {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel.scripted(
                """{"category":"billing","urgent":true}""",
                "Streaming hello.",
                "not json",
                "still not json",
            )
            this.checkpointer = checkpointer
        }
        application {
            install(Authentication) { testBasic() }
            routing { authenticate { supportRoutes(agent) } }
        }
        val classified = client.post("/support/classify") {
            basicAuth("alice", "secret")
            setBody("""{"message":"I was charged twice","conversationId":"support-1"}""")
        }
        assertEquals(HttpStatusCode.OK, classified.status)
        assertEquals("""{"category":"billing","urgent":true}""", classified.bodyAsText())
        assertTrue(checkpointer.load(conversationIdFor("alice", "support-1")!!).isNotEmpty())
        assertTrue(checkpointer.load(conversationIdFor("bob", "support-1")!!).isEmpty())
        assertTrue(checkpointer.load("support-1").isEmpty())

        val stream = client.post("/support/stream") {
            basicAuth("alice", "secret")
            setBody("""{"message":"Hi","conversationId":"support-1"}""")
        }
        assertEquals(HttpStatusCode.OK, stream.status)
        val events = stream.bodyAsText()
        assertTrue("event: token" in events, events)
        assertTrue("event: completed" in events, events)

        val failed = client.post("/support/classify") {
            basicAuth("alice", "secret")
            setBody("""{"message":"Classify again"}""")
        }
        assertEquals(HttpStatusCode.BadGateway, failed.status)
        val body = failed.bodyAsText()
        assertTrue("\"type\":\"structured_output\"" in body, body)
        assertTrue("KAIT-E105" in body, body)
    }

    @Test
    fun `readme typed context install example`() = testApplication {
        val seen = mutableListOf<String>()
        val agent = createAgent<ChatContext> {
            model = FakeModel.scripted("Hello, typed.")
            middleware {
                beforeAgent { state, context ->
                    seen += context.userId
                    state
                }
            }
        }
        application {
            install(Authentication) { testBasic() }
            // region install-with-context
            install(Kait) {
                agentWithContext(agent) { call ->
                    ChatContext(userId = call.principal<UserIdPrincipal>()!!.name)
                }
                principalId = { call -> call.principal<UserIdPrincipal>()?.name }
            }
            // endregion
            routing { authenticate { kaitAgent("/chat") } }
        }
        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            basicAuth("alice", "secret")
            setBody("""{"message":"Hi"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("Hello, typed." in response.bodyAsText())
        assertEquals(listOf("alice"), seen)
    }

    @Test
    fun `readme error body example`() = testApplication {
        application {
            install(Authentication) { testBasic() }
            install(Kait) {
                agent = createAgent {
                    model = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "upstream detail")))
                    maxRetries = 0
                }
                principalId = { call -> call.principal<UserIdPrincipal>()?.name }
            }
            routing { authenticate { kaitAgent("/chat") } }
        }
        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            basicAuth("alice", "secret")
            setBody("""{"message":"Hi"}""")
        }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(
            Json.parseToJsonElement(
                """{"error": {"type": "provider_error", "message": "The model provider request failed. Retry later.", "retryable": true, "code": "KAIT-E301"}}""",
            ),
            Json.parseToJsonElement(response.bodyAsText()),
        )
    }
}
