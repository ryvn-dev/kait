@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class LineItem(@Description("Stock keeping unit, such as A-100.") val sku: String, val count: Int = 1)

@Serializable
private data class Invoice(
    @Description("Total in USD, tax included.") val total: Double,
    @Description("One entry per line of the invoice.") val items: List<LineItem>,
    @Description("Null when the invoice names no buyer.") val buyer: String? = null,
    @Description("The most expensive line.") val largest: LineItem? = null,
)

/** Property descriptions on both OpenAI wire formats, in a schema that keeps the rules strict mode sets. */
class DescribedSchemaTest {
    private val schema = StructuredOutput(Invoice.serializer()).schema

    private val sentKeywords =
        setOf("type", "description", "properties", "required", "additionalProperties", "items", "anyOf", "enum")

    private suspend fun bodyOf(api: OpenAiApi, reply: String): JsonObject {
        var captured = ""
        val engine = MockEngine { request ->
            captured = (request.body as TextContent).text
            respond(reply, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "m",
            api = api,
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        model.complete(
            ModelRequest(model, listOf(Message.User("hi")))
                .withTools(listOf(ToolSpec("file_invoice", "File an invoice", schema)))
                .withStep(0)
                .withResponseSchema(schema, "Invoice"),
        )
        return Json.parseToJsonElement(captured).jsonObject
    }

    private fun assertStrict(schema: JsonElement, path: String) {
        val node = schema.jsonObject
        assertEquals(emptySet(), node.keys - sentKeywords, "$path has a keyword the adapter did not send before")
        node["description"]?.let { assertTrue((it as JsonPrimitive).isString, "$path: a description is a string") }
        node["properties"]?.jsonObject?.let { properties ->
            assertEquals("object", node["type"]?.jsonPrimitive?.content, path)
            assertEquals(JsonPrimitive(false), node["additionalProperties"], path)
            assertEquals(properties.keys, node["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(), path)
            properties.forEach { (name, property) -> assertStrict(property, "$path.$name") }
        }
        node["items"]?.let { assertStrict(it, "$path[]") }
        (node["anyOf"] as? JsonArray)?.forEach { assertStrict(it, "$path?") }
    }

    private fun assertDescribed(schema: JsonElement) {
        fun JsonElement.property(name: String) = jsonObject["properties"]!!.jsonObject[name]!!.jsonObject
        fun JsonElement.description() = jsonObject["description"]?.jsonPrimitive?.content
        assertEquals("Total in USD, tax included.", schema.property("total").description())
        assertEquals("One entry per line of the invoice.", schema.property("items").description())
        assertEquals("Null when the invoice names no buyer.", schema.property("buyer").description())
        assertEquals("The most expensive line.", schema.property("largest").description())
        val sku = "Stock keeping unit, such as A-100."
        assertEquals(sku, schema.property("items")["items"]!!.property("sku").description())
        assertEquals(sku, schema.property("largest")["anyOf"]!!.jsonArray.first().property("sku").description())
    }

    @Test
    fun `chat completions sends the descriptions in a schema that keeps the strict rules`() = runTest {
        val body = bodyOf(
            OpenAiApi.ChatCompletions,
            """{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}""",
        )
        val format = body["response_format"]!!.jsonObject["json_schema"]!!.jsonObject
        assertEquals(JsonPrimitive(true), format["strict"])
        assertStrict(format["schema"]!!, "Invoice")
        assertDescribed(format["schema"]!!)
        assertDescribed(body["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["parameters"]!!)
    }

    @Test
    fun `responses sends the descriptions in a schema that keeps the strict rules`() = runTest {
        val body = bodyOf(
            OpenAiApi.Responses,
            """{"output":[{"type":"message","content":[{"type":"output_text","text":"{}"}]}],"status":"completed"}""",
        )
        val format = body["text"]!!.jsonObject["format"]!!.jsonObject
        assertEquals(JsonPrimitive(true), format["strict"])
        assertStrict(format["schema"]!!, "Invoice")
        assertDescribed(format["schema"]!!)
        assertDescribed(body["tools"]!!.jsonArray.single().jsonObject["parameters"]!!)
    }
}
