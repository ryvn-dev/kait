package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpenAiRefusalTest {
    private fun model(body: String, api: OpenAiApi, type: String = "application/json") =
        OpenAiChatModel(
            apiKey = ApiKey("test"),
            model = "m",
            api = api,
            httpClient = HttpClient(MockEngine {
                respond(
                    ByteReadChannel(body),
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, type),
                )
            }) { expectSuccess = false },
        )

    private fun request(model: OpenAiChatModel) =
        ModelRequest(model, listOf(Message.User("x")))

    @Test
    fun `chat completion refusal is its own field not text`() = runBlocking {
        val model = model(
            """{"choices":[{"message":{"content":null,"refusal":"I cannot."},"finish_reason":"stop"}]}""",
            OpenAiApi.ChatCompletions,
        )
        val response = model.complete(request(model))
        assertEquals("", response.message.text)
        assertEquals("I cannot.", response.refusal)
    }

    @Test
    fun `responses refusal part is its own field not text`() = runBlocking {
        val model = model(
            """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"No way."}]}]}""",
            OpenAiApi.Responses,
        )
        val response = model.complete(request(model))
        assertEquals("", response.message.text)
        assertEquals("No way.", response.refusal)
    }

    @Test
    fun `chat stream refusal delta is not text`() = runBlocking {
        val body = "data: {\"choices\":[{\"delta\":{\"refusal\":\"No.\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
        val model = model(body, OpenAiApi.ChatCompletions, "text/event-stream")
        val chunks = model.stream(request(model)).toList()
        assertTrue(chunks.all { it.textDelta.isEmpty() })
        assertEquals("No.", chunks.mapNotNull { it.refusalDelta }.joinToString(""))
    }

    @Test
    fun `responses stream refusal delta is not text`() = runBlocking {
        val body = "data: {\"type\":\"response.refusal.delta\",\"delta\":\"No.\"}\n\n" +
            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"No.\"}]}]}}\n\n"
        val model = model(body, OpenAiApi.Responses, "text/event-stream")
        val chunks = model.stream(request(model)).toList()
        assertTrue(chunks.all { it.textDelta.isEmpty() })
        assertTrue(chunks.mapNotNull { it.refusalDelta }.joinToString("").contains("No."))
    }
}
