package dev.ryvn.kait

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoryJsonGoldenTest {
    private val withDefaults = Json { encodeDefaults = true }
    private val history = ListSerializer(Message.serializer())
    private val city = buildJsonObject { put("city", "Taipei") }
    private val chart = buildJsonObject { put("v", 1) }

    private val conversation = listOf(
        Message.System("be brief"),
        Message.User("hi"),
        Message.User("see chart", listOf(TextContentPart("see chart"), UnknownContentPart("acme.chart", chart))),
        Message.Assistant("", listOf(ToolCall("call_1", "lookup", city), ToolCall("call_2", "lookup", JsonObject(emptyMap()), "bad json"))),
        Message.ToolOutput("call_1", "Sunny", toolName = "lookup"),
        Message.ToolOutput("call_2", "Error: bad json", isError = true),
        Message.Assistant("Sunny.", parts = listOf(TextContentPart("Sunny."))),
    )

    private val compact = "[" +
        """{"type":"dev.ryvn.kait.Message.System","text":"be brief"},""" +
        """{"type":"dev.ryvn.kait.Message.User","text":"hi"},""" +
        """{"type":"dev.ryvn.kait.Message.User","text":"see chart","parts":[{"type":"text","payload":{"text":"see chart"}},""" +
        """{"type":"acme.chart","payload":{"v":1}}]},""" +
        """{"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"call_1","name":"lookup","arguments":{"city":"Taipei"}},""" +
        """{"id":"call_2","name":"lookup","arguments":{},"argumentsError":"bad json"}]},""" +
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"call_1","text":"Sunny","toolName":"lookup"},""" +
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"call_2","text":"Error: bad json","isError":true},""" +
        """{"type":"dev.ryvn.kait.Message.Assistant","text":"Sunny.","parts":[{"type":"text","payload":{"text":"Sunny."}}]}""" +
        "]"

    private val full = "[" +
        """{"type":"dev.ryvn.kait.Message.System","text":"be brief"},""" +
        """{"type":"dev.ryvn.kait.Message.User","text":"hi","parts":[]},""" +
        """{"type":"dev.ryvn.kait.Message.User","text":"see chart","parts":[{"type":"text","payload":{"text":"see chart"}},""" +
        """{"type":"acme.chart","payload":{"v":1}}]},""" +
        """{"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"call_1","name":"lookup","arguments":{"city":"Taipei"},"argumentsError":null},""" +
        """{"id":"call_2","name":"lookup","arguments":{},"argumentsError":"bad json"}],"parts":[]},""" +
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"call_1","text":"Sunny","isError":false,"toolName":"lookup"},""" +
        """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"call_2","text":"Error: bad json","isError":true},""" +
        """{"type":"dev.ryvn.kait.Message.Assistant","text":"Sunny.","toolCalls":[],"parts":[{"type":"text","payload":{"text":"Sunny."}}]}""" +
        "]"

    @Test
    fun `a stored conversation encodes byte for byte and decodes to the same messages`() {
        assertEquals(compact, Json.encodeToString(history, conversation))
        assertEquals(full, withDefaults.encodeToString(history, conversation))
        assertEquals(conversation, Json.decodeFromString(history, compact))
        assertEquals(conversation, Json.decodeFromString(history, full))
        assertEquals(compact, Json.encodeToString(history, Json.decodeFromString(history, compact)))
        assertEquals(full, withDefaults.encodeToString(history, withDefaults.decodeFromString(history, full)))
    }

    @Test
    fun `each message kind encodes byte for byte on its own`() {
        val pinned = listOf(
            Message.System("be brief") to """{"type":"dev.ryvn.kait.Message.System","text":"be brief"}""",
            Message.User("hi") to """{"type":"dev.ryvn.kait.Message.User","text":"hi"}""",
            Message.Assistant("ok") to """{"type":"dev.ryvn.kait.Message.Assistant","text":"ok"}""",
            Message.ToolOutput("c1", "ok") to """{"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"c1","text":"ok"}""",
        )
        for ((message, json) in pinned) {
            assertEquals(json, Json.encodeToString(Message.serializer(), message))
            assertEquals(message, Json.decodeFromString(Message.serializer(), json))
        }
    }

    @Test
    fun `a tool call encodes byte for byte with its own serializer`() {
        assertEquals(
            """{"id":"call_1","name":"lookup","arguments":{"city":"Taipei"}}""",
            Json.encodeToString(ToolCall.serializer(), ToolCall("call_1", "lookup", city)),
        )
        assertEquals(
            """{"id":"call_1","name":"lookup","arguments":{"city":"Taipei"},"argumentsError":null}""",
            withDefaults.encodeToString(ToolCall.serializer(), ToolCall("call_1", "lookup", city)),
        )
        assertEquals(
            ToolCall("call_2", "lookup", JsonObject(emptyMap()), "bad json"),
            Json.decodeFromString(ToolCall.serializer(), """{"id":"call_2","name":"lookup","arguments":{},"argumentsError":"bad json"}"""),
        )
    }

    @Test
    fun `messages written with only their required fields still decode`() {
        val minimal = "[" +
            """{"type":"dev.ryvn.kait.Message.User","text":"hi"},""" +
            """{"type":"dev.ryvn.kait.Message.Assistant","text":"ok"},""" +
            """{"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"c1","name":"lookup","arguments":{}}]}""" +
            "]"
        assertEquals(
            listOf(
                Message.User("hi", emptyList()),
                Message.Assistant("ok", emptyList(), emptyList()),
                Message.Assistant("", listOf(ToolCall("c1", "lookup", JsonObject(emptyMap()), null)), emptyList()),
            ),
            Json.decodeFromString(history, minimal),
        )
    }
}
