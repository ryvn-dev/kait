package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class OpenAiRequestOptionsTest {
    private val objectSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("label", buildJsonObject { put("type", "string") })
        })
    }

    private val arraySchema = buildJsonObject {
        put("type", "array")
        put("items", buildJsonObject { put("type", "string") })
    }

    private fun request(
        model: OpenAiChatModel,
        schema: JsonObject,
    ) = ModelRequest(
        model = model,
        messages = listOf(Message.User("hi")),
    )
        .withTools(
            listOf(
                ToolSpec("t", "tool", buildJsonObject { put("type", "object") }),
            ),
        )
        .withStep(0)
        .withResponseSchema(schema, "Out")

    private suspend fun captureBody(
        api: OpenAiApi = OpenAiApi.ChatCompletions,
        strict: Boolean = true,
        extraBody: JsonObject = JsonObject(emptyMap()),
        schema: JsonObject = objectSchema,
        reasoningEffort: String? = null,
    ): JsonObject {
        var captured = ""
        val engine = MockEngine { request ->
            captured = (request.body as io.ktor.http.content.TextContent).text
            val payload = if (api == OpenAiApi.Responses) {
                """{"output":[{"type":"message","content":[{"type":"output_text","text":"{}"}]}],"status":"completed"}"""
            } else {
                """{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}"""
            }
            respond(
                ByteReadChannel(payload),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "m",
            api = api,
            structuredOutputStrict = strict,
            extraBody = extraBody,
            reasoningEffort = reasoningEffort,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        model.complete(request(model, schema))
        return Json.parseToJsonElement(captured).jsonObject
    }

    @Test
    fun retryAfterHttpDateParses() = runTest {
        // The IMF-fixdate of RFC 9110, with its two-digit day: RFC_1123_DATE_TIME writes "1 Jan", which the reader refuses.
        val date = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
            .plusSeconds(90)
            .format(java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US))
        val engine = MockEngine {
            respond(
                ByteReadChannel("""{"error":{"message":"slow down"}}"""),
                HttpStatusCode.TooManyRequests,
                headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.RetryAfter to listOf(date),
                ),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = kotlin.test.assertFailsWith<dev.ryvn.kait.RateLimitException> {
            model.complete(request(model, objectSchema))
        }
        assertTrue(kotlin.test.assertNotNull(error.retryAfter) in 80.seconds..90.seconds)
    }

    @Test
    fun strictStructuredOutputCanBeTurnedOff() = runTest {
        val body = captureBody(strict = false)
        val format = body["response_format"]!!.jsonObject["json_schema"]!!.jsonObject
        assertEquals("false", format["strict"]!!.jsonPrimitive.content)
    }

    @Test
    fun nonObjectRootSchemaOmitsNativeFormat() = runTest {
        assertFalse(captureBody(schema = arraySchema).containsKey("response_format"))
        val responses = captureBody(api = OpenAiApi.Responses, schema = arraySchema)
        assertFalse(responses.containsKey("text"))
    }

    @Test
    fun extraBodyReplacesWholeDefaultFieldsAndNeverTheFieldsTheRequestFills() = runTest {
        val chat = captureBody(
            reasoningEffort = "low",
            extraBody = buildJsonObject {
                put("temperature", 0.1)
                put("reasoning_effort", "high")
                put("model", "other")
                put("stream", true)
                put("messages", "from extraBody")
                put("tools", "from extraBody")
                put("response_format", "from extraBody")
            },
        )
        assertEquals("0.1", chat["temperature"]!!.jsonPrimitive.content)
        assertEquals("high", chat["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals("m", chat["model"]!!.jsonPrimitive.content)
        assertEquals("false", chat["stream"]!!.jsonPrimitive.content)
        assertEquals("hi", chat["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("t", chat["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("json_schema", chat["response_format"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val responses = captureBody(
            api = OpenAiApi.Responses,
            reasoningEffort = "low",
            extraBody = buildJsonObject {
                put("store", true)
                put("reasoning", buildJsonObject { put("summary", "auto") })
                put("text", buildJsonObject { put("verbosity", "low") })
                put("input", "from extraBody")
            },
        )
        assertEquals("true", responses["store"]!!.jsonPrimitive.content)
        assertEquals(buildJsonObject { put("summary", "auto") }, responses["reasoning"])
        assertEquals(setOf("format"), responses["text"]!!.jsonObject.keys)
        assertEquals("hi", responses["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun extraBodyToolChoiceWins() = runTest {
        val body = captureBody(
            extraBody = buildJsonObject { put("tool_choice", "none") },
        )
        assertEquals("none", body["tool_choice"]!!.jsonPrimitive.content)
        assertTrue(body.containsKey("response_format"))
    }
}
