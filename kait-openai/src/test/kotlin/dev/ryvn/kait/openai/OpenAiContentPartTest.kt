@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.UnknownContentPart
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAiContentPartTest {
    private fun modelWith(engine: MockEngine): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "gpt-6-luna",
        httpClient = HttpClient(engine) { expectSuccess = false },
    )

    private fun partRequest(model: OpenAiChatModel): ModelRequest = ModelRequest(
        model = model,
        messages = listOf(
            Message.User(
                text = "look at this",
                parts = listOf(
                    UnknownContentPart("acme.chart", buildJsonObject { put("id", "c1") }),
                ),
            ),
        ),
    )

    @Test
    fun `unsupported content part surfaces as E212 before any http call`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls += 1
            respond(
                content = """{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = modelWith(engine)

        val error = assertFailsWith<KaitConfigurationException> { model.complete(partRequest(model)) }

        assertEquals("KAIT-E212", error.code)
        assertEquals(0, calls)
    }

    @Test
    fun `unsupported content part on stream also surfaces as E212`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls += 1
            respond(
                content = "data: [DONE]\n\n",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = modelWith(engine)

        val error = assertFailsWith<KaitConfigurationException> {
            model.stream(partRequest(model)).toList()
        }

        assertEquals("KAIT-E212", error.code)
        assertTrue(error.message!!.contains("acme.chart"), error.message)
        assertEquals(0, calls)
    }
}
