package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitException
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
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProviderErrorNamesEndpointTest {
    private val chat = "https://models.example.test/v1/chat/completions"
    private val responses = "https://models.example.test/v1/responses"

    private fun failure(api: OpenAiApi, streamed: Boolean, engine: MockEngine): String = runBlocking {
        val model = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            baseUrl = "https://models.example.test/v1",
            api = api,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val request = ModelRequest(model, listOf(Message.User("hi")))
        assertFailsWith<KaitException> { if (streamed) model.stream(request).toList() else model.complete(request) }.message!!
    }

    private fun failure(api: OpenAiApi, body: String, streamed: Boolean, status: HttpStatusCode = HttpStatusCode.OK): String =
        failure(
            api, streamed,
            MockEngine {
                val type = if (streamed) "text/event-stream" else "application/json"
                respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, type))
            },
        )

    private fun firstWords(message: String): String = message.substringBefore(" (body length")

    @Test
    fun `a reply that cannot be read names the endpoint that sent it`() {
        val replies = listOf(
            Triple(OpenAiApi.ChatCompletions, "not json", "Provider returned invalid JSON from $chat"),
            Triple(OpenAiApi.ChatCompletions, """{"choices":[]}""", "Provider response from $chat had no choices"),
            Triple(OpenAiApi.ChatCompletions, """{"choices":[{}]}""", "Provider sent a choice without a message object from $chat"),
            Triple(
                OpenAiApi.ChatCompletions, """{"choices":[{"message":{"content":5}}]}""",
                "Provider sent message content that is neither text nor a list of parts with string text from $chat",
            ),
            Triple(OpenAiApi.Responses, """{"status":"completed"}""", "Provider response from $responses had no output"),
        )
        for ((api, body, expected) in replies) {
            assertEquals("KAIT-E301: $expected", firstWords(failure(api, body, streamed = false)), body)
        }
    }

    @Test
    fun `a stream that cannot be read names the endpoint that sent it`() {
        for ((api, endpoint) in listOf(OpenAiApi.ChatCompletions to chat, OpenAiApi.Responses to responses)) {
            assertEquals(
                "KAIT-E301: Provider sent a malformed streaming chunk from $endpoint",
                firstWords(failure(api, "data: {bad\n\n", streamed = true)),
            )
        }
        assertEquals(
            "KAIT-E301: Provider stream from $chat ended before a finish_reason or [DONE] was received, so the reply may be incomplete",
            failure(OpenAiApi.ChatCompletions, "data: {\"choices\":[]}\n\n", streamed = true).substringBefore(". Retry"),
        )
        assertEquals(
            "KAIT-E301: Provider stream from $responses ended before response.completed or response.incomplete was received, so " +
                "the reply may be incomplete",
            failure(OpenAiApi.Responses, "data: {\"type\":\"response.created\"}\n\n", streamed = true).substringBefore(". Retry"),
        )
    }

    @Test
    fun `a provider that was not reached or limits the rate comes with the next step`() {
        assertEquals(
            "KAIT-E301: Could not reach provider at $chat: Connection refused. Check the network and baseUrl, and that the " +
                "server runs.",
            failure(OpenAiApi.ChatCompletions, streamed = false, MockEngine { throw IOException("Connection refused") }),
        )
        assertEquals(
            "KAIT-E302: Rate limited by provider (HTTP 429) from $chat: Slow down. Send fewer requests, or raise the limit with " +
                "the provider.",
            failure(
                OpenAiApi.ChatCompletions, """{"error":{"message":"Slow down."}}""", streamed = false, HttpStatusCode.TooManyRequests,
            ),
        )
    }
}
