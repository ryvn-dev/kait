package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The typed reasoning effort lists the known values and sends the same string the String form sends. */
@OptIn(ExperimentalKaitApi::class)
class ReasoningEffortTest {
    private suspend fun sentBody(build: (HttpClient) -> OpenAiChatModel): JsonObject {
        var captured = ""
        val client = HttpClient(
            MockEngine { request ->
                captured = (request.body as TextContent).text
                respond(
                    """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) { expectSuccess = false }
        val model = build(client)
        model.complete(ModelRequest(model = model, messages = listOf(Message.User("hi"))))
        return Json.parseToJsonElement(captured).jsonObject
    }

    @Test
    fun `each typed value sends the string of its name`() = runTest {
        val expected = mapOf(
            ReasoningEffort.None to "none",
            ReasoningEffort.Minimal to "minimal",
            ReasoningEffort.Low to "low",
            ReasoningEffort.Medium to "medium",
            ReasoningEffort.High to "high",
            ReasoningEffort.XHigh to "xhigh",
            ReasoningEffort.Max to "max",
        )
        for ((effort, wire) in expected) {
            assertEquals(wire, effort.value)
            val body = sentBody { openAi(model = "m", apiKey = ApiKey("test-key"), reasoningEffort = effort, httpClient = it) }
            assertEquals(wire, body["reasoning_effort"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `the typed and the String forms send the same request`() = runTest {
        val typed = sentBody { openAi(model = "m", apiKey = ApiKey("test-key"), reasoningEffort = ReasoningEffort.High, httpClient = it) }
        val text = sentBody { openAi(model = "m", apiKey = ApiKey("test-key"), reasoningEffort = "high", httpClient = it) }
        assertEquals(text, typed)
    }

    @Test
    fun `a value the list lacks passes through and equality is by value`() = runTest {
        val custom = ReasoningEffort("provider-specific")
        val body = sentBody { openAi(model = "m", apiKey = ApiKey("test-key"), reasoningEffort = custom, httpClient = it) }
        assertEquals("provider-specific", body["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals(ReasoningEffort("low"), ReasoningEffort.Low)
        assertEquals(ReasoningEffort.Low.hashCode(), ReasoningEffort("low").hashCode())
        assertNotEquals(ReasoningEffort.Low, ReasoningEffort.High)
        assertEquals("ReasoningEffort(low)", ReasoningEffort.Low.toString())
    }
}
