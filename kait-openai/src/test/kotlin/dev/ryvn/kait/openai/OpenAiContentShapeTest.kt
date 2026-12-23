package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAiContentShapeTest {

    private fun model(api: OpenAiApi, body: String, contentType: String): OpenAiChatModel {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        }
        return OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            api = api,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    private fun chatBody(content: String) =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":$content},""" +
            """"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2}}"""

    private fun complete(api: OpenAiApi, body: String) = runBlocking {
        val model = model(api, body, "application/json")
        model.complete(ModelRequest(model, listOf(Message.User("hi"))))
    }

    private fun stream(api: OpenAiApi, events: List<String>) = runBlocking {
        val model = model(api, events.joinToString("") { "data: $it\n\n" }, "text/event-stream")
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
    }

    private fun assertMalformed(block: () -> Unit) {
        val error = assertFailsWith<ProviderException> { block() }
        assertEquals("KAIT-E301", error.code)
        assertTrue(error.message!!.contains("content"), error.message)
    }

    @Test
    fun `chat content array of text parts is joined in order through the agent`() = runBlocking {
        val body = chatBody("""[{"type":"text","text":"Hello"},{"type":"text","text":" there"}]""")
        val agent = createAgent {
            model = model(OpenAiApi.ChatCompletions, body, "application/json")
            maxRetries = 0
        }
        assertEquals("Hello there", agent.invoke("hi").text)
    }

    @Test
    fun `chat content parts of other types are skipped`() {
        val body = chatBody(
            """[{"type":"text","text":"A"},{"type":"image_url","image_url":{"url":"x"}},""" +
                """{"type":"text","text":"B"}]""",
        )
        assertEquals("AB", complete(OpenAiApi.ChatCompletions, body).message.text)
    }

    @Test
    fun `chat content that is neither null text nor parts is a provider error`() {
        for (content in listOf("42", "true", """{"text":"Hello"}""")) {
            assertMalformed { complete(OpenAiApi.ChatCompletions, chatBody(content)) }
        }
    }

    @Test
    fun `chat text part without string text is a provider error`() {
        for (part in listOf("""{"type":"text"}""", """{"type":"text","text":7}""", "\"Hello\"")) {
            assertMalformed { complete(OpenAiApi.ChatCompletions, chatBody("[$part]")) }
        }
    }

    @Test
    fun `chat null content with tool calls stays an empty text`() {
        val body = """{"choices":[{"index":0,"message":{"role":"assistant","content":null,""" +
            """"tool_calls":[{"id":"c1","type":"function","function":{"name":"lookup",""" +
            """"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        val response = complete(OpenAiApi.ChatCompletions, body)
        assertEquals("", response.message.text)
        assertEquals("lookup", response.message.toolCalls.single().name)
    }

    @Test
    fun `chat streamed delta content array is joined in order`() {
        val chunks = stream(
            OpenAiApi.ChatCompletions,
            listOf(
                """{"choices":[{"delta":{"content":[{"type":"text","text":"Hel"},{"type":"text","text":"lo"}]}}]}""",
                """{"choices":[{"delta":{"content":[{"type":"other","x":1},{"type":"text","text":" there"}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                "[DONE]",
            ),
        )
        assertEquals("Hello there", chunks.joinToString("") { it.textDelta })
    }

    @Test
    fun `chat streamed delta content that is not text or parts is a provider error`() {
        assertMalformed {
            stream(
                OpenAiApi.ChatCompletions,
                listOf("""{"choices":[{"delta":{"content":12}}]}""", "[DONE]"),
            )
        }
    }

    @Test
    fun `responses message content given as a string is the text`() {
        val body = """{"status":"completed","output":[{"type":"message","content":"Hello there"}]}"""
        assertEquals("Hello there", complete(OpenAiApi.Responses, body).message.text)
    }

    @Test
    fun `responses output text part without string text is a provider error`() {
        for (part in listOf("""{"type":"output_text"}""", """{"type":"output_text","text":3}""")) {
            val body = """{"status":"completed","output":[{"type":"message","content":[$part]}]}"""
            assertMalformed { complete(OpenAiApi.Responses, body) }
        }
    }

    @Test
    fun `responses message content that is neither text nor parts is a provider error`() {
        val body = """{"status":"completed","output":[{"type":"message","content":5}]}"""
        assertMalformed { complete(OpenAiApi.Responses, body) }
    }

    @Test
    fun `responses streamed text delta that is not a string is a provider error`() {
        assertMalformed {
            stream(
                OpenAiApi.Responses,
                listOf(
                    """{"type":"response.output_text.delta","delta":{"text":"Hi"}}""",
                    """{"type":"response.completed"}""",
                ),
            )
        }
    }
}
