package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolParameterType
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class KoogSchemasTest {
    @Test
    fun aKoogDescriptorSurvivesTheTripThroughKaitJsonSchema() {
        val descriptor = bookTool().descriptor

        val spec = ToolSpec(descriptor.name, descriptor.description, KoogSchemas.toJsonSchema(descriptor))

        assertEquals(descriptor, KoogSchemas.toDescriptor(spec))
        assertEquals("Flight number", descriptor.requiredParameters.first { it.name == "flight" }.description)
    }

    @Test
    fun aSchemaKaitGeneratesBecomesAKoogDescriptor() {
        val spec = ToolsBuilder<Unit>().apply {
            readTool<BookingArgs>("book", "Book seats") { "unused" }
        }.build().single().spec

        val descriptor = KoogSchemas.toDescriptor(spec)

        assertEquals(listOf("flight", "seats"), descriptor.requiredParameters.map { it.name })
        assertEquals(listOf("seat", "notes"), descriptor.optionalParameters.map { it.name })
        val types = (descriptor.requiredParameters + descriptor.optionalParameters).associate { it.name to it.type }
        assertEquals(ToolParameterType.String, types["flight"])
        assertEquals(ToolParameterType.Integer, types["seats"])
        assertEquals(ToolParameterType.List(ToolParameterType.String), types["notes"])
        val seat = assertIs<ToolParameterType.AnyOf>(types["seat"])
        assertEquals(
            listOf(ToolParameterType.Enum(arrayOf("Window", "Aisle")), ToolParameterType.Null),
            seat.types.map { it.type },
        )
    }

    @Test
    fun schemaKeywordsADescriptorCannotCarryFailInsteadOfBeingDropped() {
        val spec = ToolSpec(
            "lookup",
            "Lookup",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("id", buildJsonObject { put("\$ref", "#/\$defs/Id") }) })
            },
        )

        val error = assertFailsWith<IllegalArgumentException> { KoogSchemas.toDescriptor(spec) }

        assertTrue("\$ref" in error.message!!)
        assertTrue("tool 'lookup'.id" in error.message!!)
    }
}
