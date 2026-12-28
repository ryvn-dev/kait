@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class CoverageGapQuote(val amount: Int)

class ContentAndEventRoundTripTest {
    @Test
    fun `text content part round trips through its envelope and a message`() {
        val part = TextContentPart("hello")
        assertEquals("text", part.type)
        assertEquals(buildJsonObject { put("text", "hello") }, part.payload())
        assertEquals(part, contentPartFromJson(part.toJson()))

        val message = Message.User("hello", listOf(part))
        val json = Json { encodeDefaults = true }
        assertEquals(message, json.decodeFromString<Message>(json.encodeToString<Message>(message)))
    }

    @Test
    fun `a factory registered for text rehydrates instead of the built in part`() {
        val envelope = TextContentPart("hello").toJson()
        val rehydrated = contentPartFromJson(
            envelope,
            mapOf("text" to { payload -> UnknownContentPart("text", payload) }),
        )
        assertIs<UnknownContentPart>(rehydrated)
        assertEquals(envelope, rehydrated.toJson())
    }

    @Test
    fun `malformed text and non string type envelopes fail loudly`() {
        assertFailsWith<SerializationException> {
            contentPartFromJson(buildJsonObject {
                put("type", "text")
                put("payload", buildJsonObject { put("text", 3) })
            })
        }
        assertFailsWith<SerializationException> {
            contentPartFromJson(buildJsonObject {
                put("type", "text")
                put("payload", buildJsonObject { })
            })
        }
        assertFailsWith<SerializationException> {
            contentPartFromJson(buildJsonObject {
                put("type", 3)
                put("payload", buildJsonObject { })
            })
        }
    }

    @Test
    fun `structured output type name keeps the package that schema name drops`() {
        val output = StructuredOutput(serializer<CoverageGapQuote>())
        assertEquals("CoverageGapQuote", output.schemaName)
        assertTrue(output.typeName.endsWith(".CoverageGapQuote"), output.typeName)
        assertTrue(output.typeName != output.schemaName)
    }

    @Test
    fun `every event kind round trips with its envelope`() {
        val stamper = AgentEventStamper("run-9")
        val events = listOf(
            AgentEvent.Token("Hel"),
            AgentEvent.ToolStarted("call-1", "lookup", buildJsonObject { put("city", "Taipei") }),
            AgentEvent.ToolFinished("call-1", "lookup", "unknown", isError = true, ToolCallOutcome.Unknown),
            AgentEvent.ToolFinished("call-2", "book", "denied", isError = true, ToolCallOutcome.Rejected),
            AgentEvent.Custom("acme.progress", buildJsonObject { put("percent", 40) }),
            AgentEvent.Completed("done", Usage(3, 2), FinishReason.Length),
        ).map { stamper.stamp(it) }

        events.forEachIndexed { index, event ->
            val decoded = decodeAgentEvent(encodeAgentEvent(event))
            assertEquals(event, decoded)
            assertEquals("run-9", decoded.runId)
            assertEquals("run-9:$index", decoded.eventId)
            assertEquals(index.toLong(), decoded.sequence)
            assertEquals(2, decoded.schemaVersion)
        }
        val completed = assertIs<AgentEvent.Completed>(decodeAgentEvent(encodeAgentEvent(events.last())))
        assertEquals(FinishReason.Length, completed.finishReason)
        assertEquals(Usage(3, 2), completed.usage)
    }

    @Test
    fun `version 1 tool finished infers its outcome from isError`() {
        val failed = assertIs<AgentEvent.ToolFinished>(
            decodeAgentEvent(buildJsonObject {
                put("type", "tool_finished")
                put("id", "call-1")
                put("name", "lookup")
                put("result", "boom")
                put("isError", true)
            }),
        )
        assertEquals(ToolCallOutcome.Failed, failed.outcome)
        assertEquals(1, failed.schemaVersion)

        val completed = assertIs<AgentEvent.ToolFinished>(
            decodeAgentEvent(buildJsonObject {
                put("type", "tool_finished")
                put("id", "call-2")
                put("name", "lookup")
                put("result", "ok")
                put("isError", false)
            }),
        )
        assertEquals(ToolCallOutcome.Completed, completed.outcome)
    }

    private fun finished(isError: Boolean, outcome: String?): ToolCallOutcome =
        assertIs<AgentEvent.ToolFinished>(
            decodeAgentEvent(buildJsonObject {
                put("schemaVersion", 2)
                put("type", "tool_finished")
                put("id", "call-1")
                put("name", "book")
                put("result", "text")
                put("isError", isError)
                if (outcome != null) put("outcome", outcome)
            }),
        ).outcome

    @Test
    fun `every outcome this version knows decodes as itself, whatever isError says`() {
        for (outcome in ToolCallOutcome.entries) {
            assertEquals(listOf(outcome, outcome), listOf(false, true).map { finished(it, outcome.name) })
        }
    }

    @Test
    fun `an outcome this version does not know decodes as Unknown, never as Completed`() {
        for (name in listOf("Deferred", "completed", "")) {
            assertEquals(listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Unknown), listOf(false, true).map { finished(it, name) }, "'$name'")
        }
    }

    @Test
    fun `an event without an outcome is told by isError`() {
        assertEquals(ToolCallOutcome.Completed, finished(isError = false, outcome = null))
        assertEquals(ToolCallOutcome.Failed, finished(isError = true, outcome = null))
    }

    @Test
    fun `schema version zero fails instead of being guessed at`() {
        val error = assertFailsWith<IllegalArgumentException> {
            decodeAgentEvent(buildJsonObject {
                put("type", "token")
                put("schemaVersion", 0)
                put("text", "hi")
            })
        }
        assertTrue("versions 1 and 2" in error.message.orEmpty(), error.message.orEmpty())
    }
}
