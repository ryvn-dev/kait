@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StatelessConversationIdNoHistoryTest {

    private fun app(model: FakeModel, block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                install(Kait) {
                    agent = createAgent {
                        this.model = model
                        checkpointer = InMemoryCheckpointer()
                        maxRetries = 0
                    }
                    principalId = { call -> call.request.headers["X-User"] }
                }
                routing { kaitAgent("/chat") }
            }
            block()
        }

    private suspend fun ApplicationTestBuilder.post(body: String) = client.post("/chat") {
        contentType(ContentType.Application.Json)
        header("X-User", "alice")
        setBody(body)
    }

    @Test
    fun `omitted conversation id keeps no history across two posts`() {
        val model = FakeModel.scripted("first answer", "second answer")
        app(model) {
            val first = post("""{"message":"secret first"}""")
            assertEquals(HttpStatusCode.OK, first.status)
            assertTrue(first.bodyAsText().contains("first answer"))
            val second = post("""{"message":"who am i"}""")
            assertEquals(HttpStatusCode.OK, second.status)
            assertTrue(second.bodyAsText().contains("second answer"))
        }
        val secondRequest = model.requests[1].messages.joinToString { it.toString() }
        assertTrue("secret first" !in secondRequest, secondRequest)
        assertTrue("first answer" !in secondRequest, secondRequest)
    }

    @Test
    fun `blank conversation id keeps no history across two posts`() {
        val model = FakeModel.scripted("first answer", "second answer")
        app(model) {
            val first = post("""{"message":"secret first","conversationId":"  "}""")
            assertEquals(HttpStatusCode.OK, first.status)
            assertTrue(first.bodyAsText().contains("first answer"))
            val second = post("""{"message":"who am i","conversationId":"  "}""")
            assertEquals(HttpStatusCode.OK, second.status)
            assertTrue(second.bodyAsText().contains("second answer"))
        }
        val secondRequest = model.requests[1].messages.joinToString { it.toString() }
        assertTrue("secret first" !in secondRequest, secondRequest)
        assertTrue("first answer" !in secondRequest, secondRequest)
    }
}
