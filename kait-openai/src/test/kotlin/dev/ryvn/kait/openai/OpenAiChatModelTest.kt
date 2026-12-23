package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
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

class OpenAiChatModelTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun modelWith(engine: MockEngine): OpenAiChatModel =
        OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "gpt-6-luna",
            reasoningEffort = "none",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )

    private fun request(model: OpenAiChatModel): ModelRequest = ModelRequest(
        model = model,
        messages = listOf(Message.System("Be brief."), Message.User("Weather in Taipei?")),
    )
        .withTools(
            listOf(
                ToolSpec(
                    name = "get_weather",
                    description = "Get weather",
                    parameters = buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("city", buildJsonObject { put("type", "string") })
                        })
                    },
                ),
            ),
        )
        .withStep(0)

    @Test
    fun `complete sends chat completions request shape`() = runTest {
        var captured: HttpRequestData? = null
        var capturedBody = ""
        val engine = MockEngine { req ->
            captured = req
            capturedBody = req.body.toByteArray().decodeToString()
            respond(
                content = """
                    {"choices":[{"message":{"role":"assistant","content":"Sunny."},
                    "finish_reason":"stop"}],
                    "usage":{"prompt_tokens":11,"completion_tokens":3}}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val response = model.complete(request(model))

        assertEquals("Sunny.", response.message.text)
        assertEquals(FinishReason.Stop, response.finishReason)
        assertEquals(11, response.usage?.inputTokens)
        assertEquals(3, response.usage?.outputTokens)

        val req = captured!!
        assertEquals("https://api.openai.com/v1/chat/completions", req.url.toString())
        assertEquals("Bearer test-key", req.headers[HttpHeaders.Authorization])
        val body = Json.parseToJsonElement(capturedBody).jsonObject
        assertEquals("gpt-6-luna", body["model"]?.jsonPrimitive?.content)
        assertEquals("none", body["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals(false, body["stream"]?.jsonPrimitive?.content?.toBoolean())
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("user", messages[1].jsonObject["role"]?.jsonPrimitive?.content)
        val tool = body["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", tool["type"]?.jsonPrimitive?.content)
        assertEquals(
            "get_weather",
            tool["function"]!!.jsonObject["name"]?.jsonPrimitive?.content,
        )
        assertEquals("auto", body["tool_choice"]?.jsonPrimitive?.content)
    }

    @Test
    fun `complete parses tool calls`() = runTest {
        val engine = MockEngine {
            respond(
                content = """
                    {"choices":[{"message":{"role":"assistant","content":null,
                    "tool_calls":[{"id":"call_1","type":"function",
                    "function":{"name":"get_weather","arguments":"{\"city\":\"Taipei\"}"}}]},
                    "finish_reason":"tool_calls"}],
                    "usage":{"prompt_tokens":20,"completion_tokens":8}}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val response = model.complete(request(model))
        assertEquals(FinishReason.ToolCalls, response.finishReason)
        val call = response.message.toolCalls.single()
        assertEquals("call_1", call.id)
        assertEquals("get_weather", call.name)
        assertEquals("Taipei", call.arguments["city"]?.jsonPrimitive?.content)
    }

    @Test
    fun `structured output sends json schema response format`() = runTest {
        var capturedBody = ""
        val engine = MockEngine { req ->
            capturedBody = req.body.toByteArray().decodeToString()
            respond(
                content = """
                    {"choices":[{"message":{"role":"assistant",
                    "content":"{\"label\":\"positive\",\"score\":0.9}"},
                    "finish_reason":"stop"}]}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("label", buildJsonObject { put("type", "string") })
                put("score", buildJsonObject { put("type", "number") })
            })
            put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("label"))))
        }
        model.complete(request(model).withResponseSchema(schema, "Sentiment"))
        val body = Json.parseToJsonElement(capturedBody).jsonObject
        val format = body["response_format"]!!.jsonObject
        assertEquals("json_schema", format["type"]?.jsonPrimitive?.content)
        val jsonSchema = format["json_schema"]!!.jsonObject
        assertEquals("Sentiment", jsonSchema["name"]?.jsonPrimitive?.content)
        assertEquals(true, jsonSchema["strict"]?.jsonPrimitive?.content?.toBoolean())
        val required = jsonSchema["schema"]!!.jsonObject["required"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("label", "score"), required)
    }

    @Test
    fun `stream parses sse chunks and tool call deltas`() = runTest {
        val sse = """
            data: {"choices":[{"delta":{"content":"Sun"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"ny"},"finish_reason":null}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_9","type":"function","function":{"name":"get_weather","arguments":"{\"city\":"}}]},"finish_reason":null}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Taipei\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":30,"completion_tokens":12}}

            data: [DONE]

        """.trimIndent()
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(sse),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = modelWith(engine)
        val chunks = model.stream(request(model)).toList()
        assertEquals(listOf("Sun", "ny"), chunks.map { it.textDelta }.filter { it.isNotEmpty() })
        val final = chunks.last()
        assertEquals(FinishReason.ToolCalls, final.finishReason)
        assertEquals(30, final.usage?.inputTokens)
        val call = final.toolCalls.single()
        assertEquals("call_9", call.id)
        assertEquals("get_weather", call.name)
        assertEquals("Taipei", call.arguments["city"]?.jsonPrimitive?.content)
    }

    @Test
    fun `malformed tool arguments surface argumentsError instead of empty object`() = runTest {
        val engine = MockEngine {
            respond(
                content = """
                    {"choices":[{"message":{"role":"assistant","content":"",
                    "tool_calls":[{"id":"call_1","type":"function","function":
                    {"name":"get_weather","arguments":"{\"city\":"}}]},
                    "finish_reason":"tool_calls"}]}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val call = model.complete(request(model)).message.toolCalls.single()
        assertTrue(call.argumentsError != null)
        assertTrue(call.argumentsError!!.contains("malformed"))
    }

    @Test
    fun `non-object tool arguments surface argumentsError`() = runTest {
        val engine = MockEngine {
            respond(
                content = """
                    {"choices":[{"message":{"role":"assistant","content":"",
                    "tool_calls":[{"id":"call_1","type":"function","function":
                    {"name":"get_weather","arguments":"[\"Taipei\"]"}}]},
                    "finish_reason":"tool_calls"}]}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val call = model.complete(request(model)).message.toolCalls.single()
        assertTrue(call.argumentsError != null)
    }

    @Test
    fun `stream malformed chunk throws provider exception`() = runTest {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("data: {not json}\n\ndata: [DONE]\n\n"),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val model = modelWith(engine)
        val error = assertFailsWith<ProviderException> {
            model.stream(request(model)).toList()
        }
        assertTrue(error.message!!.contains("malformed streaming chunk"))
    }

    @Test
    fun `http 429 maps to rate limit exception`() = runTest {
        val engine = MockEngine {
            respond(
                content = """{"error":{"message":"Slow down"}}""",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.RetryAfter to listOf("7"),
                ),
            )
        }
        val model = modelWith(engine)
        val error = assertFailsWith<RateLimitException> { model.complete(request(model)) }
        assertEquals(7, error.retryAfter?.inWholeSeconds)
        assertTrue(error.message!!.contains("Slow down"))
    }

    @Test
    fun `http error maps to provider exception without leaking key`() = runTest {
        val engine = MockEngine {
            respond(
                content = """{"error":{"message":"Invalid model"}}""",
                status = HttpStatusCode.BadRequest,
                headers = jsonHeaders,
            )
        }
        val model = modelWith(engine)
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        assertEquals(400, error.statusCode)
        assertTrue(error.message!!.contains("Invalid model"))
        assertTrue(!error.message!!.contains("test-key"))
    }
}

private suspend fun io.ktor.http.content.OutgoingContent.toByteArray(): ByteArray =
    when (this) {
        is io.ktor.http.content.TextContent -> text.encodeToByteArray()
        is io.ktor.http.content.ByteArrayContent -> bytes()
        else -> ByteArray(0)
    }
