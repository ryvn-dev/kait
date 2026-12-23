package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ResponsesApiTest {

    private fun mockModel(
        body: String,
        contentType: String = "application/json",
        status: HttpStatusCode = HttpStatusCode.OK,
        onRequest: (String, String) -> Unit = { _, _ -> },
    ): OpenAiChatModel {
        val engine = MockEngine { req ->
            onRequest(req.url.toString(), (req.body as TextContent).text)
            respond(
                content = ByteReadChannel(body),
                status = status,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        }
        return OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "gpt-6-luna",
            api = OpenAiApi.Responses,
            reasoningEffort = "none",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    private fun request(model: OpenAiChatModel): ModelRequest = ModelRequest(
        model = model,
        messages = listOf(
            Message.System("Be brief."),
            Message.User("Weather in Taipei?"),
            Message.Assistant(
                "",
                listOf(
                    ToolCall(
                        "call_1",
                        "get_weather",
                        buildJsonObject { put("city", "Taipei") },
                    ),
                ),
            ),
            Message.ToolOutput("call_1", "Sunny"),
            Message.User("Thanks"),
        ),
    )
        .withTools(
            listOf(
                ToolSpec(
                    name = "get_weather",
                    description = "Get weather",
                    parameters = buildJsonObject {
                        put("type", "object")
                        put(
                            "properties",
                            buildJsonObject {
                                put("city", buildJsonObject { put("type", "string") })
                            },
                        )
                    },
                ),
            ),
        )
        .withResponseSchema(
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("label", buildJsonObject { put("type", "string") })
                    },
                )
            },
            "Sentiment",
        )

    @Test
    fun `request mapping uses instructions input tools and text format`() = runBlocking {
        var url = ""
        var capturedBody = ""
        val body = "{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[" +
            "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"," +
            "\"text\":\"Sunny.\"}]}],\"usage\":{\"input_tokens\":11," +
            "\"output_tokens\":3,\"total_tokens\":14}}"
        val model = mockModel(body) { requestUrl, requestBody ->
            url = requestUrl
            capturedBody = requestBody
        }
        val response = model.complete(request(model))

        assertEquals("https://api.openai.com/v1/responses", url)
        assertEquals("Sunny.", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertEquals(11, response.usage?.inputTokens)
        assertEquals(3, response.usage?.outputTokens)

        val parsed = Json.parseToJsonElement(capturedBody).jsonObject
        assertEquals("gpt-6-luna", parsed["model"]?.jsonPrimitive?.content)
        assertEquals("Be brief.", parsed["instructions"]?.jsonPrimitive?.content)
        assertEquals(false, parsed["store"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            "none",
            parsed["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content,
        )
        assertEquals("auto", parsed["tool_choice"]?.jsonPrimitive?.content)
        val input = parsed["input"]!!.jsonArray
        assertEquals("user", input[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals(
            "function_call",
            input[1].jsonObject["type"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "call_1",
            input[1].jsonObject["call_id"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "function_call_output",
            input[2].jsonObject["type"]?.jsonPrimitive?.content,
        )
        assertEquals("Sunny", input[2].jsonObject["output"]?.jsonPrimitive?.content)
        val tool = parsed["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", tool["type"]?.jsonPrimitive?.content)
        assertEquals("get_weather", tool["name"]?.jsonPrimitive?.content)
        assertEquals(false, tool["strict"]?.jsonPrimitive?.content?.toBoolean())
        val format = parsed["text"]!!.jsonObject["format"]!!.jsonObject
        assertEquals("json_schema", format["type"]?.jsonPrimitive?.content)
        assertEquals("Sentiment", format["name"]?.jsonPrimitive?.content)
        assertEquals(true, format["strict"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun `complete parses function call output`() = runBlocking {
        val body = "{\"status\":\"completed\",\"output\":[" +
            "{\"type\":\"function_call\",\"call_id\":\"call_9\",\"name\":\"get_weather\"," +
            "\"arguments\":\"{\\\"city\\\":\\\"Taipei\\\"}\"}]," +
            "\"usage\":{\"input_tokens\":20,\"output_tokens\":8}}"
        val model = mockModel(body)
        val response = model.complete(request(model))
        assertEquals(FinishReason.ToolCalls, response.finishReason)
        val call = response.message.toolCalls.single()
        assertEquals("call_9", call.id)
        assertEquals("get_weather", call.name)
        assertEquals("Taipei", call.arguments["city"]?.jsonPrimitive?.content)
    }

    @Test
    fun `incomplete max output tokens maps to LENGTH`() = runBlocking {
        val body = "{\"status\":\"incomplete\",\"incomplete_details\":" +
            "{\"reason\":\"max_output_tokens\"},\"output\":[{\"type\":\"message\"," +
            "\"content\":[{\"type\":\"output_text\",\"text\":\"partial\"}]}]," +
            "\"usage\":{\"input_tokens\":5,\"output_tokens\":100}}"
        val model = mockModel(body)
        val response = model.complete(request(model))
        assertEquals("partial", response.message.text)
        assertEquals(FinishReason.Length, response.finishReason)
    }

    @Test
    fun `incomplete content filter maps to CONTENT_FILTER`() = runBlocking {
        val body = "{\"status\":\"incomplete\",\"incomplete_details\":" +
            "{\"reason\":\"content_filter\"},\"output\":[{\"type\":\"message\"," +
            "\"content\":[{\"type\":\"output_text\",\"text\":\"partial\"}]}]," +
            "\"usage\":{\"input_tokens\":5,\"output_tokens\":3}}"
        val model = mockModel(body)
        val response = model.complete(request(model))
        assertEquals("partial", response.message.text)
        assertEquals(FinishReason.ContentFilter, response.finishReason)
    }

    @Test
    fun `failed response throws typed provider error`() = runBlocking {
        val body = "{\"status\":\"failed\",\"error\":{\"code\":\"server_error\"," +
            "\"message\":\"upstream overloaded\"},\"output\":[]}"
        val model = mockModel(body)
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        assertTrue(error.message!!.contains("upstream overloaded"))
        assertTrue(error.message!!.contains("/responses"))
    }

    @Test
    fun `stream parses text and function call deltas and completed usage`() = runBlocking {
        val sse = listOf(
            "data: {\"type\":\"response.created\",\"response\":{\"status\":\"in_progress\"}}",
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Sun\"}",
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ny\"}",
            "data: {\"type\":\"response.output_item.added\",\"output_index\":1," +
                "\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\"," +
                "\"call_id\":\"call_9\",\"name\":\"get_weather\",\"arguments\":\"\"}}",
            "data: {\"type\":\"response.function_call_arguments.delta\"," +
                "\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"{\\\"city\\\":\"}",
            "data: {\"type\":\"response.function_call_arguments.delta\"," +
                "\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"\\\"Taipei\\\"}\"}",
            "data: {\"type\":\"response.function_call_arguments.done\"," +
                "\"item_id\":\"fc_1\",\"output_index\":1," +
                "\"arguments\":\"{\\\"city\\\":\\\"Taipei\\\"}\"}",
            "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"," +
                "\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\"," +
                "\"text\":\"Sunny\"}]},{\"type\":\"function_call\",\"call_id\":\"call_9\"," +
                "\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Taipei\\\"}\"}]," +
                "\"usage\":{\"input_tokens\":30,\"output_tokens\":12}}}",
        ).joinToString("\n\n") + "\n\n"
        val model = mockModel(sse, "text/event-stream")
        val chunks = model.stream(request(model)).toList()
        assertEquals(
            listOf("Sun", "ny"),
            chunks.map { it.textDelta }.filter { it.isNotEmpty() },
        )
        val final = chunks.last()
        assertEquals(FinishReason.ToolCalls, final.finishReason)
        assertEquals(30, final.usage?.inputTokens)
        val call = final.toolCalls.single()
        assertEquals("call_9", call.id)
        assertEquals("Taipei", call.arguments["city"]?.jsonPrimitive?.content)
    }

    @Test
    fun `stream incomplete maps to LENGTH`() = runBlocking {
        val sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n" +
            "data: {\"type\":\"response.incomplete\",\"response\":" +
            "{\"status\":\"incomplete\",\"incomplete_details\":" +
            "{\"reason\":\"max_output_tokens\"},\"output\":[{\"type\":\"message\"," +
            "\"content\":[{\"type\":\"output_text\",\"text\":\"partial\"}]}]," +
            "\"usage\":{\"input_tokens\":5,\"output_tokens\":100}}}\n\n"
        val model = mockModel(sse, "text/event-stream")
        val chunks = model.stream(request(model)).toList()
        assertEquals("partial", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Length, chunks.last().finishReason)
    }

    @Test
    fun `stream failed and error events throw typed`() = runBlocking {
        val failed = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Partial\"}\n\n" +
            "data: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"," +
            "\"error\":{\"code\":\"server_error\",\"message\":\"upstream overloaded\"}}}\n\n"
        val failedModel = mockModel(failed, "text/event-stream")
        val failedError = assertFailsWith<ProviderException> {
            failedModel.stream(request(failedModel)).toList()
        }
        assertTrue(failedError.message!!.contains("upstream overloaded"))

        val errorEvent = "data: {\"type\":\"error\",\"code\":502," +
            "\"message\":\"gateway error\"}\n\n"
        val errorModel = mockModel(errorEvent, "text/event-stream")
        val error = assertFailsWith<ProviderException> {
            errorModel.stream(request(errorModel)).toList()
        }
        assertEquals(502, error.statusCode)
        assertTrue(error.message!!.contains("gateway error"))
    }

    @Test
    fun `stream cut before terminal event fails typed`() = runBlocking {
        val sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"The answer is\"}\n\n"
        val model = mockModel(sse, "text/event-stream")
        val error = assertFailsWith<ProviderException> {
            model.stream(request(model)).toList()
        }
        assertTrue(error.message!!.contains("response.completed"))
    }

    @Test
    fun `missing scope 401 names the responses endpoint`() = runBlocking {
        val body = "{\"error\":{\"message\":\"Missing scopes: model.request\"}}"
        val model = mockModel(body, status = HttpStatusCode.Unauthorized)
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        assertEquals(401, error.statusCode)
        assertTrue(error.message!!.contains("/responses"))
        assertTrue(error.message!!.contains("switch the OpenAI API mode"))
    }
}
