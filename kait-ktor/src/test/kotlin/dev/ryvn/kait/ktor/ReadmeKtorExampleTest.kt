package dev.ryvn.kait.ktor

import dev.ryvn.kait.InMemoryCheckpointer
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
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
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReadmeKtorExampleTest {

    private fun Application.module() {
        install(Authentication) {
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
}
