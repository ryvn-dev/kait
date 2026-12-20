@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ContentPartSerializerTest {
    @Test
    fun `serializer writes the type and payload envelope`() {
        val encoded = Json.encodeToString(ContentPartSerializer, TextContentPart("hello"))
        assertEquals("""{"type":"text","payload":{"text":"hello"}}""", encoded)
        assertEquals("dev.ryvn.kait.ContentPart", ContentPartSerializer.descriptor.serialName)
    }

    @Test
    fun `serializer decodes an unknown type as a preserved unknown part`() {
        val decoded = Json.decodeFromString(
            ContentPartSerializer,
            """{"type":"acme.chart","payload":{"points":[1,2]}}""",
        )
        val unknown = assertIs<UnknownContentPart>(decoded)
        assertEquals("acme.chart", unknown.type)
        assertEquals(
            buildJsonObject { put("points", kotlinx.serialization.json.JsonArray(listOf(
                kotlinx.serialization.json.JsonPrimitive(1),
                kotlinx.serialization.json.JsonPrimitive(2),
            ))) },
            unknown.payload(),
        )
        assertEquals(decoded, Json.decodeFromString(
            ContentPartSerializer,
            Json.encodeToString(ContentPartSerializer, decoded),
        ))
    }

    @Test
    fun `serializer refuses a malformed envelope instead of dropping it`() {
        assertFailsWith<SerializationException> {
            Json.decodeFromString(ContentPartSerializer, """{"type":"acme.chart"}""")
        }
        assertFailsWith<SerializationException> {
            Json.decodeFromString(ContentPartSerializer, """{"payload":{}}""")
        }
    }
}
