@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EventEnvelopeTest {

    @Test
    fun `a schema version 2 reader reads a version 1 payload`() {
        val token = decodeAgentEvent(buildJsonObject {
            put("type", "token")
            put("text", "hello")
        }) as AgentEvent.Token
        assertEquals("hello", token.text)
        assertEquals(1, token.schemaVersion)
        assertEquals("", token.runId)
        assertEquals(0, token.sequence)

        val completed = decodeAgentEvent(buildJsonObject {
            put("type", "completed")
            put("text", "done")
            put("finishReason", "STOP")
            put("usage", buildJsonObject {
                put("inputTokens", 3)
                put("outputTokens", 2)
            })
        }) as AgentEvent.Completed
        assertEquals(FinishReason.Stop, completed.finishReason)
        assertEquals(Usage(3, 2), completed.usage)
        assertEquals(1, completed.schemaVersion)
    }

    @Test
    fun `version 2 envelope round trips`() {
        val event = AgentEvent.ToolFinished("call-1", "lookup", "ok", isError = false)
            .stamped("run-1", 4)
        val decoded = decodeAgentEvent(encodeAgentEvent(event)) as AgentEvent.ToolFinished
        assertEquals("run-1", decoded.runId)
        assertEquals("run-1:4", decoded.eventId)
        assertEquals(4, decoded.sequence)
        assertEquals(2, decoded.schemaVersion)
        assertEquals(ToolCallOutcome.Completed, decoded.outcome)
    }

    @Test
    fun `streamed events carry run identity and increasing sequence`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup"),
                FakeStep.reply("done"),
            )
            retries = 0
            tools {
                readTool<EnvelopeLookupInput>("lookup", "Look up") { "found" }
            }
        }
        val events = agent.stream("go").toList()
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it.runId.isNotEmpty() && it.schemaVersion == 2 })
        assertEquals(events.indices.map { it.toLong() }, events.map { it.sequence })
        assertEquals(
            events.map { "${it.runId}:${it.sequence}" },
            events.map { it.eventId },
        )
    }
}

@kotlinx.serialization.Serializable
private data class EnvelopeLookupInput(val query: String = "")
