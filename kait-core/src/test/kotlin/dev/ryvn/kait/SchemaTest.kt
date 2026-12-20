package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import java.util.concurrent.atomic.AtomicInteger

enum class TempUnit { CELSIUS, FAHRENHEIT }

@Serializable
data class Location(val city: String, val country: String? = null)

@Serializable
data class ForecastInput(
    val location: Location,
    val days: Int,
    val unit: TempUnit,
    val tags: List<String>,
    val precise: Boolean = false,
    val note: String? = null,
)

@Serializable
data class UnsupportedInput(val values: Map<String, String>)

class SchemaTest {

    private fun schemaOf(): JsonObject {
        val builder = ToolsBuilder<Unit>()
        builder.readTool<ForecastInput>("forecast", "Forecast") { "ok" }
        return builder.build().single().parameters
    }

    @Test
    fun `schema covers nested enum list nullable and optional`() {
        val schema = schemaOf()
        assertEquals("object", schema["type"]?.jsonPrimitive?.content)
        val properties = schema["properties"]!!.jsonObject

        val location = properties["location"]!!.jsonObject
        assertEquals("object", location["type"]?.jsonPrimitive?.content)
        assertEquals(
            setOf("city", "country"),
            location["properties"]!!.jsonObject.keys,
        )
        val country = location["properties"]!!.jsonObject["country"]!!.jsonObject
        assertTrue(country.containsKey("anyOf"))

        assertEquals("integer", properties["days"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("CELSIUS", "FAHRENHEIT"),
            properties["unit"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val tags = properties["tags"]!!.jsonObject
        assertEquals("array", tags["type"]?.jsonPrimitive?.content)
        assertEquals("string", tags["items"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("boolean", properties["precise"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        assertTrue(properties["note"]!!.jsonObject.containsKey("anyOf"))

        val required = schema["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("location", "days", "unit", "tags"), required)
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
    }

    @Test
    fun `unsupported type fails fast at registration`() {
        val builder = ToolsBuilder<Unit>()
        val error = assertFailsWith<KaitConfigurationException> {
            builder.readTool<UnsupportedInput>("bad", "Bad") { "ok" }
        }
        assertTrue(error.message!!.contains("bad"))
        assertTrue(error.message!!.contains("maps are not supported"))
    }

    @Test
    fun `tool arguments parse into input type`() = runTest {
        val fake = dev.ryvn.kait.test.FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall(
                "forecast",
                buildJsonObject {
                    put("location", buildJsonObject { put("city", "Taipei") })
                    put("days", 3)
                    put("unit", "CELSIUS")
                    put("tags", JsonArray(listOf(JsonPrimitive("weekend"))))
                },
            ),
            dev.ryvn.kait.test.FakeStep.reply("Done."),
        )
        var captured: ForecastInput? = null
        val agent = createAgent {
            model = fake
            tools {
                readTool<ForecastInput>("forecast", "Forecast") { input ->
                    captured = input
                    "ok"
                }
            }
        }
        agent.invoke("Forecast")
        assertEquals(
            ForecastInput(Location("Taipei", null), 3, TempUnit.CELSIUS, listOf("weekend")),
            captured,
        )
    }

    @Test
    fun `duplicate tool names rejected`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    readTool<WeatherInput>("dup", "One") { "1" }
                    readTool<WeatherInput>("dup", "Two") { "2" }
                }
            }
        }
        assertEquals("KAIT-E216", error.code)
        assertTrue("'dup'" in error.message!!, error.message)
    }

    @Test
    fun `tool input rejects unknown keys like the schema says`() = runTest {
        val executions = AtomicInteger(0)
        val model = FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall(
                "forecast",
                buildJsonObject {
                    put("location", buildJsonObject {
                        put("city", "Taipei")
                        put("postcode", "100")
                    })
                    put("days", 3)
                    put("unit", "CELSIUS")
                    put("tags", JsonArray(emptyList()))
                },
            ),
            dev.ryvn.kait.test.FakeStep.toolCall(
                "forecast",
                buildJsonObject {
                    put("location", buildJsonObject { put("city", "Taipei") })
                    put("days", 3)
                    put("unit", "CELSIUS")
                    put("tags", JsonArray(emptyList()))
                    put("extra", true)
                },
            ),
            dev.ryvn.kait.test.FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools {
                readTool<ForecastInput>("forecast", "Forecast") {
                    executions.incrementAndGet()
                    "sunny"
                }
            }
        }
        assertEquals("done", agent.invoke("weather").text)
        assertEquals(0, executions.get())
        val results = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(2, results.size)
        assertTrue(results.all { it.isError }, results.toString())
        assertTrue("postcode" in results[0].text, results[0].text)
        assertTrue("extra" in results[1].text, results[1].text)
    }
}
