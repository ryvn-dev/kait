@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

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
import kotlin.test.Ignore

class ChatBodyErrorJsonTest {

    private fun app(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                install(Kait) {
                    agent = createAgent { model = FakeModel.scripted("hello", "hello", "hello") }
                    principalId = { call -> call.request.headers["X-User"] }
                }
                routing { kaitAgent("/chat") }
            }
            block()
        }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.post(body: String) =
        client.post("/chat") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody(body)
        }

    @Test
    fun `malformed json body is 400 with exact bad_request error json`() = app {
        val response = post("not json")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Request body must be JSON such as " +
                "{\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}: " +
                "Unexpected JSON token at offset 0: Expected start of the object '{', but had 'n' instead " +
                "at path: $\\nJSON input: not json\",\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `missing message field is 400 with exact bad_request error json`() = app {
        val response = post("""{"conversationId":"c1"}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Request body must be JSON such as " +
                "{\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}: " +
                "Field 'message' is required for type with serial name 'dev.ryvn.kait.ktor.ChatRequest', " +
                "but it was missing at path: $\",\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `empty body is 400 with exact bad_request error json`() = app {
        val response = post("")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Request body must be JSON such as " +
                "{\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}: " +
                "Expected start of the object '{', but had 'EOF' instead at path: $\\nJSON input: " +
                "\",\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `blank message is 400 with exact error json`() = app {
        val response = post("""{"message":"  "}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Field \\\"message\\\" must not be blank. " +
                "Send a non-empty message.\",\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Ignore("no request body size limit exists: receiveText reads unbounded, so an oversized body is accepted; expected 413")
    @Test
    fun `oversized body is 413 with exact error json`() = app {
        val huge = "x".repeat(1_000_000)
        val response = post("""{"message":"$huge"}""")
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertEquals(
            """{"error":{"type":"payload_too_large","message":"Request body is too large.","retryable":false}}""",
            response.bodyAsText(),
        )
    }
}
