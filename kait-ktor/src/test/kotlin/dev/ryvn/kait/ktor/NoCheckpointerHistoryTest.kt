@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Usage
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NoCheckpointerHistoryTest {

    @Test
    fun `route without a checkpointer keeps no history between requests`() = testApplication {
        val seen = mutableListOf<List<Message>>()
        val model = FakeModel { request ->
            seen += request.messages
            ModelResponse(Message.Assistant("ok"), Usage(1, 1), FinishReason.Stop)
        }
        application {
            install(Kait) {
                agent = createAgent {
                    this.model = model
                    retries = 0
                }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
        for (message in listOf("first secret", "second")) {
            val response = client.post("/chat") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                setBody("""{"message":"$message","conversationId":"c1"}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertEquals(2, seen.size)
        assertTrue(
            seen[1].none { it.toString().contains("first secret") },
            "second request carried history without a checkpointer: ${seen[1]}",
        )
    }
}
