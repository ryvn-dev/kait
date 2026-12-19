package dev.ryvn.kait

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ToolResultMessageWireTest {
    private val withDefaults = Json { encodeDefaults = true }

    private val oldCompact = """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok"}"""
    private val oldFull =
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok","isError":false}"""

    @Test
    fun `json written before the tool name existed still decodes`() {
        for (json in listOf(oldCompact, oldFull)) {
            val decoded = Json.decodeFromString(Message.serializer(), json)
            assertEquals(Message.ToolResult("c1", "ok"), decoded)
        }
    }

    @Test
    fun `a tool result without a name encodes byte for byte as before`() {
        val message: Message = Message.ToolResult("c1", "ok")
        assertEquals(oldCompact, Json.encodeToString(Message.serializer(), message))
        assertEquals(oldFull, withDefaults.encodeToString(Message.serializer(), message))
        assertEquals(
            "[$oldFull]",
            withDefaults.encodeToString(ListSerializer(Message.serializer()), listOf(message)),
        )
    }

    @Test
    fun `the tool name is absent by default and round trips when set`() {
        assertNull(Message.ToolResult("c1", "ok").toolName)
        val named: Message = Message.ToolResult("c1", "ok", toolName = "lookup")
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
        assertNotEquals(Message.ToolResult("c1", "ok"), named)
    }
}
