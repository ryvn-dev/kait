@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class EventEnvelopeGoldenTest {
    private val city = buildJsonObject { put("city", "Taipei") }
    private val progress = buildJsonObject { put("pct", 50) }

    private val events = listOf(
        AgentEvent.Token("Hel"),
        AgentEvent.ToolStarted("call_1", "lookup", city),
        AgentEvent.ToolFinished("call_1", "lookup", "Sunny", false),
        AgentEvent.ToolFinished("call_2", "book", "Error: timeout", true, ToolCallOutcome.Unknown),
        AgentEvent.Custom("acme.progress", progress),
        AgentEvent.Completed("Sunny.", Usage(3, 4), FinishReason.Stop),
    )

    private val envelopes = listOf(
        """{"runId":"run-1","eventId":"run-1:0","sequence":0,"schemaVersion":2,"type":"token","text":"Hel"}""",
        """{"runId":"run-1","eventId":"run-1:1","sequence":1,"schemaVersion":2,"type":"tool_started","id":"call_1",""" +
            """"name":"lookup","arguments":{"city":"Taipei"}}""",
        """{"runId":"run-1","eventId":"run-1:2","sequence":2,"schemaVersion":2,"type":"tool_finished","id":"call_1",""" +
            """"name":"lookup","result":"Sunny","isError":false,"outcome":"Completed"}""",
        """{"runId":"run-1","eventId":"run-1:3","sequence":3,"schemaVersion":2,"type":"tool_finished","id":"call_2",""" +
            """"name":"book","result":"Error: timeout","isError":true,"outcome":"Unknown"}""",
        """{"runId":"run-1","eventId":"run-1:4","sequence":4,"schemaVersion":2,"type":"custom",""" +
            """"customType":"acme.progress","payload":{"pct":50}}""",
        """{"runId":"run-1","eventId":"run-1:5","sequence":5,"schemaVersion":2,"type":"completed","text":"Sunny.",""" +
            """"finishReason":"Stop","usage":{"inputTokens":3,"outputTokens":4}}""",
    )

    @Test
    fun `every event kind encodes byte for byte and decodes with its envelope`() {
        val stamper = AgentEventStamper("run-1")
        events.zip(envelopes).forEachIndexed { index, (event, json) ->
            val stamped = stamper.stamp(event)
            assertEquals(json, encodeAgentEvent(stamped).toString())
            val decoded = decodeAgentEvent(Json.parseToJsonElement(json) as JsonObject)
            assertEquals(event, decoded)
            assertEquals("run-1", decoded.runId)
            assertEquals("run-1:$index", decoded.eventId)
            assertEquals(index.toLong(), decoded.sequence)
            assertEquals(2, decoded.schemaVersion)
        }
    }

    @Test
    fun `an unstamped event encodes empty envelope fields`() {
        assertEquals(
            """{"runId":"","eventId":"","sequence":0,"schemaVersion":2,"type":"token","text":"Hel"}""",
            encodeAgentEvent(AgentEvent.Token("Hel")).toString(),
        )
    }

    @Test
    fun `schema version 1 payloads still decode with empty envelope fields`() {
        val decoded = decodeAgentEvent(
            Json.parseToJsonElement("""{"type":"tool_finished","id":"call_1","name":"lookup","result":"Sunny","isError":true}""")
                as JsonObject,
        )
        assertEquals(AgentEvent.ToolFinished("call_1", "lookup", "Sunny", true, ToolCallOutcome.Failed), decoded)
        assertEquals("", decoded.runId)
        assertEquals("", decoded.eventId)
        assertEquals(0L, decoded.sequence)
        assertEquals(1, decoded.schemaVersion)
    }
}
