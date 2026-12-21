package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class ForecastCity(val name: String)

@Serializable
private data class Forecast(val city: String, val celsius: Int)

/** `readTool` with a handler that returns a value Kait encodes, and with a handler that takes no arguments. */
@OptIn(ExperimentalKaitApi::class)
class ReadToolShapesTest {
    private val oslo = buildJsonObject { put("name", "Oslo") }

    private fun tools(block: ToolsBuilder<String>.() -> Unit) = ToolsBuilder<String>().apply(block)

    @Test
    fun `a handler that returns a serializable value is sent as its JSON`() = runTest {
        val builder = tools { readTool<ForecastCity, Forecast>("forecast", "Forecast for a city") { city -> Forecast(city.name, 21) } }
        val tool = builder.build().single()
        assertEquals("name", tool.parameters["properties"]!!.jsonObject.keys.single())
        assertEquals("""{"city":"Oslo","celsius":21}""", builder.buildManaged().single().call(oslo, "ctx"))
    }

    @Test
    fun `the context form takes allow and retry, and a String value is sent as it is`() = runTest {
        val builder = tools {
            readTool<ForecastCity, Forecast>(
                "forecast", "Forecast for a city",
                allow = { _, _ -> ToolDecision.Allow },
                retry = ToolRetryPolicy.Transient(2, 1.milliseconds),
            ) { city, context -> Forecast("${city.name} for $context", 3) }
            readTool<ForecastCity, String>("summary", "Summary") { city -> "mild in ${city.name}" }
        }
        val (forecast, summary) = builder.buildManaged()
        assertEquals(ToolRetryPolicy.Transient(2, 1.milliseconds), builder.build().first().retry)
        assertEquals("""{"city":"Oslo for ctx","celsius":3}""", forecast.call(oslo, "ctx"))
        assertEquals("mild in Oslo", summary.call(oslo, "ctx"))
    }

    @Test
    fun `a String handler keeps the String overload`() = runTest {
        val tool = tools { readTool<ForecastCity>("plain", "Plain") { city -> "sunny in ${city.name}" } }.buildManaged().single()
        assertEquals("sunny in Oslo", tool.call(oslo, "ctx"))
    }

    @Test
    fun `a no-argument handler gets an empty object schema and refuses arguments it does not take`() = runTest {
        val builder = tools { readTool("clock", "Current time") { -> "12:00" } }
        val schema = builder.build().single().parameters
        assertEquals("object", schema["type"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), schema["properties"])
        val clock = builder.buildManaged().single()
        assertEquals("12:00", clock.call(JsonObject(emptyMap()), "ctx"))
        assertFailsWith<ToolException> { clock.call(buildJsonObject { put("zone", "UTC") }, "ctx") }
    }
}
