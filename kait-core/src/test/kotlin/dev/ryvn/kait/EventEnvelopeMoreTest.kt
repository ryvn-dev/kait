@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class EnvelopeInput(val city: String)

class EventEnvelopeMoreTest {

    private fun assertGapFree(events: List<AgentEvent>) {
        assertEquals(events.indices.map { it.toLong() }, events.map { it.sequence })
        assertEquals(events.size, events.map { it.eventId }.toSet().size)
        assertEquals(1, events.map { it.runId }.toSet().size)
        assertTrue(events.all { it.schemaVersion == 2 })
        assertTrue(events.all { it.eventId == "${it.runId}:${it.sequence}" })
    }

    @Test
    fun `plain reply stream is gap free from zero`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("hello there") }
        assertGapFree(agent.stream("hi").toList())
    }

    @Test
    fun `tool stream is gap free across started and finished`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("search", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<EnvelopeInput>("search", "Search") { "found" }
            }
        }
        val events = agent.stream("hi").toList()
        assertGapFree(events)
        assertTrue(events.any { it is AgentEvent.ToolStarted })
        assertTrue(events.any { it is AgentEvent.ToolFinished })
    }

    @Test
    fun `denied write stream stays gap free`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<EnvelopeInput>(
                    "book", "Book",
                    allow = { _, _ -> ToolDecision.Deny("no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> "booked" }
            }
        }
        assertGapFree(agent.stream("hi").toList())
    }

    @Test
    fun `two runs have different run ids and event ids`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("one", "two") }
        val first = agent.stream("hi").toList()
        val second = agent.stream("hi").toList()
        assertTrue(first.first().runId != second.first().runId)
        assertTrue(first.map { it.eventId }.intersect(second.map { it.eventId }.toSet()).isEmpty())
    }

    @Test
    fun `unknown event type decodes as custom instead of failing`() {
        val event = decodeAgentEvent(
            buildJsonObject {
                put("type", "future_event")
                put("schemaVersion", 2)
                put("runId", "r1")
                put("eventId", "r1:0")
                put("sequence", 0)
            },
        )
        assertTrue(event is AgentEvent.Custom)
    }

    @Test
    fun `newer schema version fails loudly`() {
        assertFailsWith<Exception> {
            decodeAgentEvent(
                buildJsonObject {
                    put("type", "token")
                    put("schemaVersion", 99)
                    put("text", "hi")
                },
            )
        }
    }

    @Test
    fun `payload without a type fails loudly`() {
        assertFailsWith<Exception> {
            decodeAgentEvent(buildJsonObject { put("schemaVersion", 2) })
        }
    }

    @Test
    fun `encoded token carries the envelope fields`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("hello") }
        val token = agent.stream("hi").toList().filterIsInstance<AgentEvent.Token>().first()
        val encoded = encodeAgentEvent(token)
        assertEquals(token.runId, encoded["runId"]?.toString()?.trim('"'))
        assertEquals(token.eventId, encoded["eventId"]?.toString()?.trim('"'))
        val decoded = decodeAgentEvent(encoded)
        assertEquals(token.eventId, decoded.eventId)
        assertEquals(token.sequence, decoded.sequence)
    }
}
