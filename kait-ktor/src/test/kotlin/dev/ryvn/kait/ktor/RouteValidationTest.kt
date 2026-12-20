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
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RouteValidationTest {

    private fun app(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                install(Kait) {
                    agent = createAgent {
                        model = FakeModel.scripted("hello", "hello", "hello", "hello", "hello")
                        checkpointer = InMemoryCheckpointer()
                    }
                    principalId = { call -> call.request.headers["X-User"] }
                }
                routing { kaitAgent("/chat") }
            }
            block()
        }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.post(
        body: String,
        user: String? = "alice",
    ) = client.post("/chat") {
        contentType(ContentType.Application.Json)
        if (user != null) header("X-User", user)
        setBody(body)
    }

    @Test
    fun `blank message is a 400 with a typed error body`() = app {
        val response = post("""{"message":"  "}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(response.bodyAsText().contains("error"))
    }

    @Test
    fun `missing message field is a 400 not a 500`() = app {
        val response = post("""{"conversationId":"c1"}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `malformed json body is a 400 not a 500`() = app {
        val response = post("not json")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `oversized conversation id is a 400`() = app {
        val longId = "x".repeat(129)
        val response = post("""{"message":"hi","conversationId":"$longId"}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `blank conversation id is stateless and succeeds`() = app {
        val response = post("""{"message":"hi","conversationId":"  "}""")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("hello"))
    }

    @Test
    fun `unknown conversation id starts a new conversation`() = app {
        val response = post("""{"message":"hi","conversationId":"never-seen"}""")
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `same conversation id under two principals does not share history`() = app {
        val first = post("""{"message":"secret of alice","conversationId":"shared"}""", "alice")
        assertEquals(HttpStatusCode.OK, first.status)
        val second = post("""{"message":"who am i","conversationId":"shared"}""", "bob")
        assertEquals(HttpStatusCode.OK, second.status)
        assertTrue(!second.bodyAsText().contains("secret of alice"))
    }
}
