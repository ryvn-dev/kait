@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.Usage
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SsePayloadGoldenTest {
    private fun events(): List<AgentEvent> {
        val stamper = AgentEventStamper("run-1")
        return listOf(
            AgentEvent.Token("Hel"),
            AgentEvent.ToolStarted("call_1", "lookup", buildJsonObject { put("city", "Taipei") }),
            AgentEvent.ToolFinished("call_1", "lookup", "Sunny", false),
            AgentEvent.ToolFinished("call_2", "book", "Error: timeout", true, ToolCallOutcome.Unknown),
            AgentEvent.Custom("acme.progress", buildJsonObject { put("pct", 50) }),
            AgentEvent.Completed("Sunny.", Usage(3, 4), FinishReason.Stop),
        ).map(stamper::stamp)
    }

    private suspend fun sse(exposeToolPayloads: Boolean): String {
        val chunks = mutableListOf<String>()
        writeAgentSse(events().asFlow(), heartbeatInterval = null, exposeToolPayloads = exposeToolPayloads) { chunks += it }
        return chunks.joinToString("")
    }

    @Test
    fun `every SSE event payload is pinned byte for byte with tool payloads hidden`() = runTest {
        assertEquals(
            ": connected\n\n" +
                "event: token\ndata: {\"text\":\"Hel\",\"runId\":\"run-1\",\"eventId\":\"run-1:0\",\"sequence\":0,\"schemaVersion\":2}\n\n" +
                "event: tool_started\ndata: {\"id\":\"call_1\",\"name\":\"lookup\",\"arguments\":null,\"runId\":\"run-1\"," +
                "\"eventId\":\"run-1:1\",\"sequence\":1,\"schemaVersion\":2}\n\n" +
                "event: tool_finished\ndata: {\"id\":\"call_1\",\"name\":\"lookup\",\"result\":null,\"isError\":false," +
                "\"outcome\":\"Completed\",\"runId\":\"run-1\",\"eventId\":\"run-1:2\",\"sequence\":2,\"schemaVersion\":2}\n\n" +
                "event: tool_finished\ndata: {\"id\":\"call_2\",\"name\":\"book\",\"result\":null,\"isError\":true," +
                "\"outcome\":\"Unknown\",\"runId\":\"run-1\",\"eventId\":\"run-1:3\",\"sequence\":3,\"schemaVersion\":2}\n\n" +
                "event: custom\ndata: {\"type\":\"acme.progress\",\"payload\":{\"pct\":50},\"runId\":\"run-1\"," +
                "\"eventId\":\"run-1:4\",\"sequence\":4,\"schemaVersion\":2}\n\n" +
                "event: completed\ndata: {\"text\":\"Sunny.\",\"finishReason\":\"STOP\",\"usage\":{\"inputTokens\":3," +
                "\"outputTokens\":4},\"runId\":\"run-1\",\"eventId\":\"run-1:5\",\"sequence\":5,\"schemaVersion\":2}\n\n",
            sse(exposeToolPayloads = false),
        )
    }

    @Test
    fun `tool SSE payloads are pinned byte for byte when exposed`() = runTest {
        val body = sse(exposeToolPayloads = true)
        assertEquals(
            listOf(
                "{\"id\":\"call_1\",\"name\":\"lookup\",\"arguments\":{\"city\":\"Taipei\"},\"runId\":\"run-1\"," +
                    "\"eventId\":\"run-1:1\",\"sequence\":1,\"schemaVersion\":2}",
                "{\"id\":\"call_1\",\"name\":\"lookup\",\"result\":\"Sunny\",\"isError\":false,\"outcome\":\"Completed\"," +
                    "\"runId\":\"run-1\",\"eventId\":\"run-1:2\",\"sequence\":2,\"schemaVersion\":2}",
                "{\"id\":\"call_2\",\"name\":\"book\",\"result\":\"Error: timeout\",\"isError\":true,\"outcome\":\"Unknown\"," +
                    "\"runId\":\"run-1\",\"eventId\":\"run-1:3\",\"sequence\":3,\"schemaVersion\":2}",
            ),
            body.lines().filter { it.startsWith("data: {\"id\"") }.map { it.removePrefix("data: ") },
        )
    }

    @Test
    fun `tool arguments and custom payloads are streamed with the digits they were written with`() = runTest {
        for (amount in listOf("100", "19.9", "19.90", "100.00", "1e2", "0.123456789012345678", "9007199254740993", "123456789012345678901234567890")) {
            val payment = Json.parseToJsonElement("""{"to":"shop","lines":[{"amount":$amount,"note":"19.90"}],"memo":null}""").jsonObject
            val stamper = AgentEventStamper("run-1")
            val events = listOf(AgentEvent.ToolStarted("call_1", "pay", payment), AgentEvent.Custom("acme.quote", payment)).map(stamper::stamp)
            val chunks = mutableListOf<String>()

            writeAgentSse(events.asFlow(), heartbeatInterval = null, exposeToolPayloads = true) { chunks += it }

            val body = chunks.joinToString("")
            assertTrue("\"arguments\":$payment," in body, body)
            assertTrue("\"payload\":$payment," in body, body)
        }
    }

    @Test
    fun `chat request JSON is pinned`() {
        assertEquals("""{"message":"hi"}""", Json.encodeToString(ChatRequest.serializer(), ChatRequest("hi")))
        assertEquals(
            """{"message":"hi","conversationId":null}""",
            kaitJson.encodeToString(ChatRequest.serializer(), ChatRequest("hi")),
        )
        assertEquals(
            """{"message":"hi","conversationId":"c-1"}""",
            Json.encodeToString(ChatRequest.serializer(), ChatRequest("hi", "c-1")),
        )
        assertEquals(ChatRequest("hi", "c-1"), kaitJson.decodeFromString(ChatRequest.serializer(), """{"message":"hi","conversationId":"c-1"}"""))
        assertEquals(ChatRequest("hi"), kaitJson.decodeFromString(ChatRequest.serializer(), """{"message":"hi"}"""))
        assertEquals(ChatRequest("hi"), kaitJson.decodeFromString(ChatRequest.serializer(), """{"message":"hi","conversationId":null}"""))
    }

    @Test
    fun `chat request compares and prints by its fields`() {
        val base = ChatRequest("hi", "c-1")
        assertEquals(ChatRequest("hi", "c-1"), base)
        assertEquals(ChatRequest("hi", "c-1").hashCode(), base.hashCode())
        assertEquals("ChatRequest(message=hi, conversationId=c-1)", base.toString())
        assertEquals("ChatRequest(message=hi, conversationId=null)", ChatRequest("hi").toString())
        kotlin.test.assertNotEquals(ChatRequest("other", "c-1"), base)
        kotlin.test.assertNotEquals(ChatRequest("hi"), base)
    }
}
