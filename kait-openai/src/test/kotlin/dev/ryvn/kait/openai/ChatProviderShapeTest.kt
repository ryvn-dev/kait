package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// Shapes from harness q22 (official provider docs): Groq, Mistral, DeepSeek,
// Fireworks, Azure OpenAI and Together chat completions.
class ChatProviderShapeTest {

    private fun model(body: String, contentType: String): OpenAiChatModel {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        }
        return OpenAiChatModel(
            apiKey = "test",
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    private fun complete(body: String): ModelResponse = runBlocking {
        val model = model(body, "application/json")
        model.complete(ModelRequest(model, listOf(Message.User("hi"))))
    }

    private fun stream(vararg events: String): List<ModelChunk> = runBlocking {
        val body = (events.toList() + "[DONE]").joinToString("") { "data: $it\n\n" }
        val model = model(body, "text/event-stream")
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
    }

    @Test
    fun `groq usage float time fields beside integer token counts still reads the tokens`() {
        val response = complete(
            """{"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":24,"completion_tokens":377,"total_tokens":401,""" +
                """"prompt_time":0.009,"completion_time":0.774,"total_time":0.783}}""",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(24, response.usage?.inputTokens)
        assertEquals(377, response.usage?.outputTokens)
    }

    @Test
    fun `groq streamed usage float time fields still read the tokens`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}],"usage":null}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":24,"completion_tokens":2,"total_tokens":26,""" +
                """"prompt_time":0.009,"completion_time":0.1,"total_time":0.109}}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(24, chunks.last().usage?.inputTokens)
        assertEquals(2, chunks.last().usage?.outputTokens)
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `groq top level x_groq is ignored`() {
        val response = complete(
            """{"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":3,"completion_tokens":1},"x_groq":{"id":"req_123"}}""",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertEquals(3, response.usage?.inputTokens)
    }

    @Ignore("Finding: Mistral model_length is a length stop but parses as Unknown, not Length.")
    @Test
    fun `mistral finish_reason model_length maps to Length`() {
        val response = complete(
            """{"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"model_length"}],""" +
                """"usage":{"prompt_tokens":3,"completion_tokens":1}}""",
        )
        assertEquals(FinishReason.Length, response.finishReason)
    }

    @Ignore("Finding: Mistral model_length is a length stop but parses as Unknown, not Length.")
    @Test
    fun `mistral streamed finish_reason model_length maps to Length`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}""",
            """{"choices":[{"delta":{},"finish_reason":"model_length"}]}""",
        )
        assertEquals(FinishReason.Length, chunks.last().finishReason)
    }

    @Test
    fun `mistral finish_reason error parses as Unknown with the text kept`() {
        val response = complete(
            """{"choices":[{"message":{"role":"assistant","content":"partial"},"finish_reason":"error"}],""" +
                """"usage":{"prompt_tokens":3,"completion_tokens":1}}""",
        )
        assertEquals("partial", response.message.text)
        assertEquals(FinishReason.Unknown, response.finishReason)
    }

    @Test
    fun `deepseek stream usage null until the last content chunk reads the final usage`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hel"},"finish_reason":null}],"usage":null}""",
            """{"choices":[{"delta":{"content":"lo"},"finish_reason":null}],"usage":null}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7,""" +
                """"prompt_cache_hit_tokens":4,"prompt_cache_miss_tokens":1}}""",
        )
        assertEquals("Hello", chunks.joinToString("") { it.textDelta })
        assertEquals(5, chunks.last().usage?.inputTokens)
        assertEquals(2, chunks.last().usage?.outputTokens)
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `fireworks perf_metrics on the final stream chunk is ignored and usage is read`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                """"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4},""" +
                """"perf_metrics":{"server-time-to-first-token":0.05}}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(3, chunks.last().usage?.inputTokens)
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `azure first stream chunk with empty choices and prompt_filter_results is skipped`() {
        val chunks = stream(
            """{"choices":[],"prompt_filter_results":[{"prompt_index":0,""" +
                """"content_filter_results":{"hate":{"filtered":false,"severity":"safe"}}}]}""",
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `azure choice level content_filter_results does not block the delta text`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null,""" +
                """"content_filter_results":{"hate":{"filtered":false,"severity":"safe"}}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop",""" +
                """"content_filter_results":{"hate":{"filtered":false,"severity":"safe"}}}]}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `together usage null and top level warnings parse with null usage`() {
        val response = complete(
            """{"choices":[{"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}],""" +
                """"usage":null,"warnings":[{"message":"something to note"}]}""",
        )
        assertEquals("Hi", response.message.text)
        assertNull(response.usage)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `together streamed usage null on every chunk finishes with null usage`() {
        val chunks = stream(
            """{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}],"usage":null,""" +
                """"warnings":[{"message":"something to note"}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":null}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertNull(chunks.last().usage)
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }
}
