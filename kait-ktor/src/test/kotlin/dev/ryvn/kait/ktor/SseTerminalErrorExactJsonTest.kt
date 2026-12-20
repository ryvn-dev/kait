@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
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

class SseTerminalErrorExactJsonTest {

    @Test
    fun `sse provider failure terminal error event JSON is exact`() = testApplication {
        application {
            install(Kait) {
                agent = createAgent {
                    model = FakeModel.ofSteps(
                        FakeStep.error(ProviderException(503, "provider down")),
                    )
                    maxRetries = 0
                }
                principalId = { call -> call.request.headers["X-User"] }
            }
            routing { kaitAgent("/chat") }
        }
        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Hi"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(
            ": connected\n\n" +
                "event: error\n" +
                "data: {\"error\":{\"type\":\"provider_error\"," +
                "\"message\":\"The model provider request failed. Retry later.\"," +
                "\"retryable\":true,\"code\":\"KAIT-E301\"}}\n\n",
            response.bodyAsText(),
        )
    }

    @Test
    fun `a stream reports a run failure before any model call as an error event in a 200 response`() = testApplication {
        val model = FakeModel.scripted("never")
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitAgent(createAgent { this.model = model; maxRetries = 0 }, "/chat") }
        }
        val failed = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Hi","conversationId":"c1"}""")
        }
        assertEquals(HttpStatusCode.OK, failed.status)
        val body = failed.bodyAsText()
        assertTrue(body.startsWith(": connected\n\nevent: error\n"), body)
        assertTrue("\"code\":\"KAIT-E210\"" in body, body)
        assertEquals(1, Regex("^event: ", RegexOption.MULTILINE).findAll(body).count(), body)
        assertEquals(0, model.requests.size)

        val rejected = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"  "}""")
        }
        assertEquals(HttpStatusCode.BadRequest, rejected.status)
        assertTrue("\"type\":\"bad_request\"" in rejected.bodyAsText())
    }
}
