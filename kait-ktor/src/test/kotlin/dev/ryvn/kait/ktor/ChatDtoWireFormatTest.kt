package dev.ryvn.kait.ktor

import dev.ryvn.kait.Usage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatDtoWireFormatTest {
    @Test
    fun `ChatResponse JSON is pinned`() {
        assertEquals(
            """{"text":"hi","finishReason":"STOP","usage":{"inputTokens":3,"outputTokens":4},""" +
                """"runId":"run-1","eventId":"run-1:4","sequence":4,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatResponse("hi", "STOP", Usage(3, 4), "run-1", "run-1:4", 4, 2)),
        )
        assertEquals(
            """{"text":"hi","finishReason":"STOP","usage":null,"runId":"","eventId":"","sequence":0,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatResponse("hi", "STOP")),
        )
        assertEquals("""{"text":"hi","finishReason":"STOP"}""", Json.encodeToString(ChatResponse("hi", "STOP")))
        assertEquals(
            ChatResponse("hi", "STOP"),
            kaitJson.decodeFromString<ChatResponse>("""{"text":"hi","finishReason":"STOP"}"""),
        )
    }

    @Test
    fun `KaitErrorResponse JSON is pinned`() {
        assertEquals(
            """{"error":{"type":"rate_limited","message":"slow down","retryable":true,"code":"KAIT-E301"}}""",
            kaitJson.encodeToString(KaitErrorResponse(KaitError("rate_limited", "slow down", true, "KAIT-E301"))),
        )
        assertEquals(
            """{"error":{"type":"bad_request","message":"no","retryable":false,"code":null}}""",
            kaitJson.encodeToString(KaitErrorResponse(KaitError("bad_request", "no", false))),
        )
        assertEquals(
            """{"error":{"type":"bad_request","message":"no","retryable":false}}""",
            Json.encodeToString(KaitErrorResponse(KaitError("bad_request", "no", false))),
        )
        assertEquals(
            """{"error":{"type":"unknown_outcome","message":"m","retryable":false,"code":"KAIT-E126","runId":"r1","why":"no_check","since":"2020-01-05T10:00:00Z"}}""",
            kaitJson.encodeToString(
                KaitErrorResponse(KaitError("unknown_outcome", "m", false, "KAIT-E126", "r1", "no_check", "2020-01-05T10:00:00Z")),
            ),
        )
        assertEquals(
            KaitErrorResponse(KaitError("bad_request", "no", false)),
            kaitJson.decodeFromString<KaitErrorResponse>(
                """{"error":{"type":"bad_request","message":"no","retryable":false}}""",
            ),
        )
    }

    @Test
    fun `ChatTokenEvent JSON is pinned`() {
        assertEquals(
            """{"text":"he","runId":"run-1","eventId":"run-1:1","sequence":1,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatTokenEvent("he", "run-1", "run-1:1", 1, 2)),
        )
        assertEquals("""{"text":"he"}""", Json.encodeToString(ChatTokenEvent("he")))
        assertEquals(ChatTokenEvent("he"), kaitJson.decodeFromString<ChatTokenEvent>("""{"text":"he"}"""))
    }

    @Test
    fun `ChatToolStartedEvent JSON is pinned`() {
        val arguments = buildJsonObject { put("city", "Taipei") }
        assertEquals(
            """{"id":"c1","name":"lookup","arguments":{"city":"Taipei"},""" +
                """"runId":"run-1","eventId":"run-1:2","sequence":2,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatToolStartedEvent("c1", "lookup", arguments, "run-1", "run-1:2", 2, 2)),
        )
        assertEquals(
            """{"id":"c1","name":"lookup","arguments":null,"runId":"","eventId":"","sequence":0,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatToolStartedEvent("c1", "lookup")),
        )
        assertEquals(
            ChatToolStartedEvent("c1", "lookup"),
            kaitJson.decodeFromString<ChatToolStartedEvent>("""{"id":"c1","name":"lookup"}"""),
        )
    }

    @Test
    fun `ChatToolFinishedEvent JSON is pinned`() {
        assertEquals(
            """{"id":"c1","name":"lookup","result":"Sunny","isError":false,"outcome":"Completed",""" +
                """"runId":"run-1","eventId":"run-1:3","sequence":3,"schemaVersion":2}""",
            kaitJson.encodeToString(
                ChatToolFinishedEvent("c1", "lookup", "Sunny", false, "Completed", "run-1", "run-1:3", 3, 2),
            ),
        )
        assertEquals(
            """{"id":"c1","name":"lookup","result":null,"isError":true,"outcome":"Failed",""" +
                """"runId":"","eventId":"","sequence":0,"schemaVersion":2}""",
            kaitJson.encodeToString(ChatToolFinishedEvent("c1", "lookup", isError = true)),
        )
        assertEquals(
            """{"id":"c1","name":"lookup","isError":true}""",
            Json.encodeToString(ChatToolFinishedEvent("c1", "lookup", isError = true)),
        )
        assertEquals(
            """{"id":"c1","name":"lookup","isError":true,"outcome":"Unknown"}""",
            Json.encodeToString(ChatToolFinishedEvent("c1", "lookup", isError = true, outcome = "Unknown")),
        )
        assertEquals(
            ChatToolFinishedEvent("c1", "lookup", isError = true),
            kaitJson.decodeFromString<ChatToolFinishedEvent>("""{"id":"c1","name":"lookup","isError":true}"""),
        )
    }
}
