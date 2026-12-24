package dev.ryvn.kait

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ToolOutputMessageWireTest {
    private val withDefaults = Json { encodeDefaults = true }

    private val oldCompact = """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok"}"""
    private val oldFull =
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok","isError":false}"""

    @Test
    fun `history written before the rename to ToolOutput decodes and encodes byte for byte`() {
        val written = """[{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok"},""" +
            """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c2","text":"Error: down","isError":true,"toolName":"lookup"}]"""
        val history = Json.decodeFromString(ListSerializer(Message.serializer()), written)

        assertEquals(
            listOf(Message.ToolOutput("c1", "ok"), Message.ToolOutput("c2", "Error: down", isError = true, toolName = "lookup")),
            history,
        )
        assertEquals(written, Json.encodeToString(ListSerializer(Message.serializer()), history))
    }

    @Test
    fun `json written before the tool name existed still decodes`() {
        for (json in listOf(oldCompact, oldFull)) {
            val decoded = Json.decodeFromString(Message.serializer(), json)
            assertEquals(Message.ToolOutput("c1", "ok"), decoded)
        }
    }

    @Test
    fun `a tool result without a name encodes byte for byte as before`() {
        val message: Message = Message.ToolOutput("c1", "ok")
        assertEquals(oldCompact, Json.encodeToString(Message.serializer(), message))
        assertEquals(oldFull, withDefaults.encodeToString(Message.serializer(), message))
        assertEquals(
            "[$oldFull]",
            withDefaults.encodeToString(ListSerializer(Message.serializer()), listOf(message)),
        )
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `parts are absent by default, and a file part this version has no type for reads back as a part`() {
        val file = """{"type":"file","payload":{"id":"ab12","bytes":3,"mediaType":"image/png"}}"""
        val json = """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok","toolName":"plot","parts":[$file]}"""

        val decoded = Json.decodeFromString(Message.serializer(), json) as Message.ToolOutput

        assertEquals("file", decoded.parts.single().type)
        assertEquals("ab12", decoded.parts.single().payload()["id"]!!.jsonPrimitive.content)
        assertEquals(json, Json.encodeToString(Message.serializer(), decoded))
        assertEquals(oldFull, withDefaults.encodeToString(Message.serializer(), Message.ToolOutput("c1", "ok").withParts(emptyList())))
    }

    @Test
    fun `the tool name is absent by default and round trips when set`() {
        assertNull(Message.ToolOutput("c1", "ok").toolName)
        val named: Message = Message.ToolOutput("c1", "ok", toolName = "lookup")
        val compact = Json.encodeToString(Message.serializer(), named)
        val full = withDefaults.encodeToString(Message.serializer(), named)
        assertEquals(
            """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok","toolName":"lookup"}""",
            compact,
        )
        assertEquals(
            """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok","isError":false,"toolName":"lookup"}""",
            full,
        )
        assertEquals(named, Json.decodeFromString(Message.serializer(), compact))
        assertEquals(named, Json.decodeFromString(Message.serializer(), full))
        assertNotEquals(Message.ToolOutput("c1", "ok"), named)
    }
}
