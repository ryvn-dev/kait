package dev.ryvn.kait.ktor

import dev.ryvn.kait.Usage
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChatDtoContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `chat request defaults conversation id to null and round trips`() {
        val decoded = json.decodeFromString<ChatRequest>("""{"message":"hi"}""")

        assertEquals(ChatRequest(message = "hi", conversationId = null), decoded)
        assertEquals(
            decoded,
            json.decodeFromString<ChatRequest>(json.encodeToString(ChatRequest.serializer(), decoded)),
        )
    }

    @Test
    fun `chat response defaults carry envelope version two`() {
        val decoded = json.decodeFromString<ChatResponse>(
            """{"text":"hi","finishReason":"STOP"}""",
        )

        assertNull(decoded.usage)
        assertEquals("", decoded.runId)
        assertEquals("", decoded.eventId)
        assertEquals(0L, decoded.sequence)
        assertEquals(2, decoded.schemaVersion)
    }

    @Test
    fun `chat response keeps usage and envelope fields when present`() {
        val response = ChatResponse(
            text = "hi",
            finishReason = "LENGTH",
            usage = Usage(inputTokens = 3, outputTokens = 4),
            runId = "run-1",
            eventId = "run-1:2",
            sequence = 2,
            schemaVersion = 2,
        )

        assertEquals(
            response,
            json.decodeFromString<ChatResponse>(json.encodeToString(ChatResponse.serializer(), response)),
        )
    }

    @Test
    fun `tool finished outcome defaults from the error flag`() {
        assertEquals(
            "Completed",
            ChatToolFinishedEvent(id = "c1", name = "lookup", isError = false).outcome,
        )
        assertEquals(
            "Failed",
            ChatToolFinishedEvent(id = "c1", name = "lookup", isError = true).outcome,
        )
        assertNull(ChatToolFinishedEvent(id = "c1", name = "lookup", isError = false).result)
        assertNull(ChatToolStartedEvent(id = "c1", name = "lookup").arguments)
    }

    @Test
    fun `error response round trips with a null code`() {
        val body = KaitErrorResponse(
            KaitError(type = "bad_request", message = "message must not be blank", retryable = false),
        )

        assertEquals(
            body,
            json.decodeFromString<KaitErrorResponse>(
                json.encodeToString(KaitErrorResponse.serializer(), body),
            ),
        )
        assertNull(body.error.code)
    }
}
