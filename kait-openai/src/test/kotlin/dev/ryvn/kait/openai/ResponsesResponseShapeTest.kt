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

class ResponsesResponseShapeTest {

    private fun complete(body: String): ModelResponse = runBlocking {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "m",
            api = OpenAiApi.Responses,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        model.complete(ModelRequest(model, listOf(Message.User("hi"))))
    }

    @Test
    fun `output with only a reasoning item parses as empty text and Stop`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[{\"type\":\"reasoning\"," +
                "\"summary\":[{\"type\":\"summary_text\",\"text\":\"thinking\"}]}]," +
                "\"usage\":{\"input_tokens\":3,\"output_tokens\":9}}",
        )
        assertEquals("", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertEquals(9, response.usage?.outputTokens)
    }

    @Test
    fun `message item with empty content parses as empty text and Stop`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[{\"type\":\"message\"," +
                "\"role\":\"assistant\",\"content\":[]}]}",
        )
        assertEquals("", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `two message items concatenate with no separator`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[" +
                "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"," +
                "\"text\":\"First.\"}]}," +
                "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"," +
                "\"text\":\"Second.\"}]}]}",
        )
        assertEquals("First.Second.", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `refusal part beside output text keeps both fields separate`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[" +
                "{\"type\":\"refusal\",\"refusal\":\"I cannot do that part.\"}," +
                "{\"type\":\"output_text\",\"text\":\"Here is the rest.\"}]}]}",
        )
        assertEquals("Here is the rest.", response.message.text)
        assertEquals("I cannot do that part.", response.refusal)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `unknown output item types are ignored`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[" +
                "{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\"}," +
                "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"," +
                "\"text\":\"Hi\"}]}," +
                "{\"type\":\"some_future_item\",\"payload\":{\"a\":1}}]}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(FinishReason.Stop, response.finishReason)
    }

    @Test
    fun `missing usage parses with null usage`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[{\"type\":\"message\"," +
                "\"content\":[{\"type\":\"output_text\",\"text\":\"Hi\"}]}]}",
        )
        assertEquals("Hi", response.message.text)
        assertEquals(null, response.usage)
    }

    @Test
    fun `incomplete max_output_tokens with a function call maps to Length`() {
        val response = complete(
            "{\"status\":\"incomplete\",\"incomplete_details\":" +
                "{\"reason\":\"max_output_tokens\"},\"output\":[" +
                "{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"," +
                "\"arguments\":\"{\\\"city\\\":\\\"Taipei\\\"}\"}]," +
                "\"usage\":{\"input_tokens\":5,\"output_tokens\":100}}",
        )
        assertEquals(FinishReason.Length, response.finishReason)
        assertEquals(1, response.message.toolCalls.size)
        assertEquals("lookup", response.message.toolCalls[0].name)
    }

    @Test
    fun `function call with empty arguments carries an arguments error`() {
        val response = complete(
            "{\"status\":\"completed\",\"output\":[" +
                "{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"lookup\"," +
                "\"arguments\":\"\"}]}",
        )
        assertEquals(FinishReason.ToolCalls, response.finishReason)
        assertEquals(1, response.message.toolCalls.size)
        assertEquals(buildJsonObject { }, response.message.toolCalls[0].arguments)
        assertTrue(
            response.message.toolCalls[0].argumentsError!!
                .contains("missing or blank JSON arguments"),
        )
    }
}
