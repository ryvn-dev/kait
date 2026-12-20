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
}
