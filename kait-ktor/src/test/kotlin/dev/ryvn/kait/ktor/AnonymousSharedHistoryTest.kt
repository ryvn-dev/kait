@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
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

class AnonymousSharedHistoryTest {

    @Test
    fun `two anonymous callers with the same conversation id share history`() = testApplication {
        val model = FakeModel.scripted("first answer", "second answer")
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
        val first = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"secret first","conversationId":"shared"}""")
        }
        assertEquals(HttpStatusCode.OK, first.status)
        assertTrue(first.bodyAsText().contains("first answer"))
        val second = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"who am i","conversationId":"shared"}""")
        }
        assertEquals(HttpStatusCode.OK, second.status)
        assertTrue(second.bodyAsText().contains("second answer"))
        val secondRequest = model.requests[1].messages.joinToString { it.toString() }
        assertTrue("secret first" in secondRequest, secondRequest)
        assertTrue("first answer" in secondRequest, secondRequest)
    }
}
