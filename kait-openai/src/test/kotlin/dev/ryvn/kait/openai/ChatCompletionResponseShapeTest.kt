package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatCompletionResponseShapeTest {

    private fun complete(body: String): ModelResponse = runBlocking {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        model.complete(ModelRequest(model, listOf(Message.User("hi"))))
    }

    @Test
    fun `content null with tool calls parses the calls and empty text`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null," +
                "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":" +
                "{\"name\":\"lookup\",\"arguments\":\"{\\\"city\\\":\\\"Taipei\\\"}\"}}]}," +
                "\"finish_reason\":\"tool_calls\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}",
        )
        assertEquals("", response.message.text)
        assertEquals(1, response.message.toolCalls.size)
        assertEquals("call_1", response.message.toolCalls[0].id)
        assertEquals("lookup", response.message.toolCalls[0].name)
        assertEquals(null, response.message.toolCalls[0].argumentsError)
        assertEquals(FinishReason.ToolCalls, response.finishReason)
    }

    @Test
    fun `empty string content parses as empty text`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"}," +
                "\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":0}}",
        )
        assertEquals("", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `missing usage parses with null usage`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"}," +
                "\"finish_reason\":\"stop\"}]}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(null, response.usage)
    }

    @Test
    fun `absent finish_reason parses as Unknown`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"}}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(FinishReason.Unknown, response.finishReason)
    }

    @Test
    fun `unknown finish_reason string parses as Unknown`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"}," +
                "\"finish_reason\":\"eos_token\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(FinishReason.Unknown, response.finishReason)
    }

    @Test
    fun `empty tool_calls array parses as no tool calls`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi\"," +
                "\"tool_calls\":[]},\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `empty string arguments carry an arguments error and empty arguments`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null," +
                "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":" +
                "{\"name\":\"lookup\",\"arguments\":\"\"}}]}," +
                "\"finish_reason\":\"tool_calls\"}]}",
        )
        assertEquals(1, response.message.toolCalls.size)
        assertEquals(buildJsonObject { }, response.message.toolCalls[0].arguments)
        assertTrue(
            response.message.toolCalls[0].argumentsError!!
                .contains("missing or blank JSON arguments"),
        )
    }

    @Test
    fun `extra unknown top-level and nested fields are ignored`() {
        val response = complete(
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1," +
                "\"model\":\"m\",\"system_fingerprint\":\"fp_1\",\"extra_top\":{\"a\":1}," +
                "\"choices\":[{\"index\":0,\"logprobs\":null,\"extra_choice\":true," +
                "\"message\":{\"role\":\"assistant\",\"content\":\"Hi\",\"annotations\":[]," +
                "\"audio\":null,\"extra_message\":\"x\"},\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4," +
                "\"prompt_tokens_details\":{\"cached_tokens\":2}}}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertEquals(3, response.usage?.inputTokens)
        assertEquals(1, response.usage?.outputTokens)
    }

    @Test
    fun `reasoning_content is not surfaced as message text`() {
        val response = complete(
            "{\"choices\":[{\"message\":{\"role\":\"assistant\"," +
                "\"reasoning_content\":\"thinking it over\",\"content\":\"Hi\"}," +
                "\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
    }
}
