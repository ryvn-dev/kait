@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@Serializable
private enum class SeatClass { ECONOMY, BUSINESS }

@JvmInline
@Serializable
private value class AirportCode(@Description("Three-letter IATA code.") val code: String)

@Serializable
private data class Passenger(@Description("Name as printed in the passport.") val name: String, val age: Int)

@Serializable
private data class FlightSearch(
    val from: AirportCode,
    @Description("Where the flight lands.") val to: AirportCode,
    @Description("Local date of departure, YYYY-MM-DD.") val day: String,
    @Description("Latest arrival, HH:MM. Null when any time will do.") val arriveBy: String? = null,
    @Description("Everyone who flies.") val passengers: List<Passenger>,
    @Description("The lead passenger.") val lead: Passenger,
    @Description("Cabin to search.") val seat: SeatClass = SeatClass.ECONOMY,
    val stops: UInt = 0u,
)

@Serializable
private data class PlainPassenger(val name: String, val age: Int)

@Serializable
@SerialName("Answer")
private data class CelsiusAnswer(@Description("Degrees Celsius.") val value: Double)

@Serializable
@SerialName("Answer")
private data class PercentAnswer(@Description("Percent, 0 to 100.") val value: Double)

class DescriptionTest {
    private fun JsonObject.property(name: String): JsonObject = this["properties"]!!.jsonObject[name]!!.jsonObject

    private fun JsonObject.description(): String? = this["description"]?.jsonPrimitive?.content

    private fun argumentsOf(block: ToolsBuilder<Unit>.() -> Unit): JsonObject =
        ToolsBuilder<Unit>().apply(block).build().single().parameters

    private val search = argumentsOf { readTool<FlightSearch>("search_flights", "Search flights") { _ -> "none" } }

    @Test
    fun `a description reaches the schema of tool arguments, nested classes included`() {
        assertEquals("Local date of departure, YYYY-MM-DD.", search.property("day").description())
        assertEquals("string", search.property("day")["type"]!!.jsonPrimitive.content)
        assertEquals("Cabin to search.", search.property("seat").description())
        assertEquals(2, search.property("seat")["enum"]!!.jsonArray.size)

        val lead = search.property("lead")
        assertEquals("The lead passenger.", lead.description())
        assertEquals("Name as printed in the passport.", lead.property("name").description())
        assertEquals(null, lead.property("age").description())

        val passengers = search.property("passengers")
        val passenger = passengers["items"]!!.jsonObject
        assertEquals("Everyone who flies.", passengers.description())
        assertEquals(null, passenger.description())
        assertEquals("Name as printed in the passport.", passenger.property("name").description())
    }

    @Test
    fun `a nullable property is described once, next to its anyOf`() {
        val arriveBy = search.property("arriveBy")

        assertEquals("Latest arrival, HH:MM. Null when any time will do.", arriveBy.description())
        assertEquals(listOf(null, null), arriveBy["anyOf"]!!.jsonArray.map { it.jsonObject.description() })
    }

    @Test
    fun `a value class brings its own description, and the property that holds it can replace it`() {
        assertEquals("Three-letter IATA code.", search.property("from").description())
        assertEquals("Where the flight lands.", search.property("to").description())
        assertEquals(null, search.property("stops").description())
    }

    @Test
    fun `a write tool's arguments and a typed answer carry the same descriptions`() {
        val write = argumentsOf {
            writeTool<Passenger>(
                "add_passenger", "Add a passenger",
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
            ) { _, _, _ -> "added" }
        }
        val answer = StructuredOutput(Passenger.serializer()).schema

        assertEquals("Name as printed in the passport.", write.property("name").description())
        assertEquals(write, answer)
    }

    @Test
    fun `answer types that differ only in their descriptions do not share a schema`() {
        assertEquals("Degrees Celsius.", StructuredOutput(CelsiusAnswer.serializer()).schema.property("value").description())
        assertEquals("Percent, 0 to 100.", StructuredOutput(PercentAnswer.serializer()).schema.property("value").description())
    }

    @Test
    fun `a class without descriptions has none in its schema, and encoding is the same either way`() {
        assertFalse("description" in StructuredOutput(PlainPassenger.serializer()).schema.toString())

        val described = Json.encodeToString(Passenger.serializer(), Passenger("Ann", 30))
        assertEquals(Json.encodeToString(PlainPassenger.serializer(), PlainPassenger("Ann", 30)), described)
        assertEquals(Passenger("Ann", 30), Json.decodeFromString(Passenger.serializer(), described))
    }
}
