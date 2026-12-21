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

class ChatBodyErrorJsonTest {

    private fun app(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application {
                install(Kait) {
                    agent = createAgent {
                        model = FakeModel.scripted("hello", "hello", "hello")
                        checkpointer = InMemoryCheckpointer()
                    }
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
                "{\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}.\"," +
                "\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `missing message field is 400 with exact bad_request error json`() = app {
        val response = post("""{"conversationId":"c1"}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Field \\\"message\\\" is required. " +
                "Send JSON such as {\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}.\"," +
                "\"retryable\":false,\"code\":null}}",
            response.bodyAsText(),
        )
    }

    @Test
    fun `empty body is 400 with exact bad_request error json`() = app {
        val response = post("")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "{\"error\":{\"type\":\"bad_request\",\"message\":\"Request body must be JSON such as " +
                "{\\\"message\\\":\\\"...\\\",\\\"conversationId\\\":\\\"...\\\"}.\"," +
                "\"retryable\":false,\"code\":null}}",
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

    @Test
    fun `unknown request fields are ignored`() = app {
        val response = post("""{"message":"hi","temperature":0.2,"userId":"bob","extra":{"a":[1]}}""")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("hello"))
    }

    @Test
    fun `wrong field types are 400 naming the field and the expected type`() = app {
        val cases = mapOf(
            """{"message":1}""" to "Field \\\"message\\\" must be a string.",
            """{"message":null}""" to "Field \\\"message\\\" must be a string.",
            """{"message":{"text":"hi"}}""" to "Field \\\"message\\\" must be a string.",
            """{"message":"hi","conversationId":5}""" to "Field \\\"conversationId\\\" must be a string or null.",
            """{"message":"hi","conversationId":["c1"]}""" to "Field \\\"conversationId\\\" must be a string or null.",
            """["hi"]""" to "Request body must be a JSON object such as",
            """"hi"""" to "Request body must be a JSON object such as",
        )
        for ((body, expected) in cases) {
            val response = post(body)
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            val text = response.bodyAsText()
            assertTrue(text.startsWith("{\"error\":{\"type\":\"bad_request\",\"message\":\"$expected"), text)
            assertTrue(text.endsWith("\"retryable\":false,\"code\":null}}"), text)
        }
    }

    @Test
    fun `request validation keeps its bounds while unknown fields pass`() = app {
        assertEquals(HttpStatusCode.BadRequest, post("{\"message\":").status)
        assertEquals(HttpStatusCode.OK, post("""{"message":"hi","temperature":0.2}""").status)
        assertEquals(HttpStatusCode.OK, post("""{"message":"hi","conversationId":"${"x".repeat(128)}"}""").status)
        assertEquals(HttpStatusCode.BadRequest, post("""{"message":"hi","conversationId":"${"x".repeat(129)}"}""").status)
        val noUser = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"hi"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, noUser.status)
    }

    @Test
    fun `no 400 body leaks serializer internals`() = app {
        val bodies = listOf(
            "not json", "", "{\"message\":", "{\"conversationId\":\"c1\"}", "{\"message\":1}",
            "{\"message\":\"hi\",\"conversationId\":5}", "[1]", "{\"message\":\"hi\",}",
            "{\"message\":\"hi\" \"x\":1}",
        )
        val internals = listOf(
            "ignoreUnknownKeys", "serial name", "JSON input", "at path", "offset", "Unexpected JSON token",
            "kotlinx", "dev.ryvn", "Exception",
        )
        for (body in bodies) {
            val response = post(body)
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            val text = response.bodyAsText()
            assertTrue(text.startsWith("{\"error\":{\"type\":\"bad_request\","), text)
            for (internal in internals) assertTrue(internal !in text, "$body leaked '$internal': $text")
        }
    }

    @Test
    fun `an oversized valid body is refused with 413 by the default limits`() = app {
        val huge = "x".repeat(1_000_000)
        val response = post("""{"message":"$huge"}""")
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertTrue("\"code\":\"KAIT-E141\"" in response.bodyAsText())
    }
}
