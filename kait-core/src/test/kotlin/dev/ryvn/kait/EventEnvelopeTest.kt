@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        val stamper = AgentEventStamper("run-1")
        repeat(4) { stamper.stamp(AgentEvent.Token("")) }
        val event = stamper.stamp(AgentEvent.ToolFinished("call-1", "lookup", "ok", isError = false))
        val decoded = decodeAgentEvent(encodeAgentEvent(event)) as AgentEvent.ToolFinished
        assertEquals("run-1", decoded.runId)
        assertEquals("run-1:4", decoded.eventId)
        assertEquals(4, decoded.sequence)
        assertEquals(2, decoded.schemaVersion)
        assertEquals(ToolCallOutcome.Completed, decoded.outcome)
    }

    @Test
    fun `a stamper numbers the events of its run from zero`() {
        val stamper = AgentEventStamper("run-2")
        val first = stamper.stamp(AgentEvent.Token("a"))
        val second = stamper.stamp(AgentEvent.Completed("a", Usage(1, 1), FinishReason.Stop))
        assertEquals(listOf("run-2", "run-2"), listOf(first.runId, second.runId))
        assertEquals(listOf(0L, 1L), listOf(first.sequence, second.sequence))
        assertEquals(listOf("run-2:0", "run-2:1"), listOf(first.eventId, second.eventId))
    }

    @Test
    fun `an event that already belongs to a run cannot be stamped again`() {
        val event = AgentEventStamper("run-1").stamp(AgentEvent.Token("a"))
        val other = AgentEventStamper("run-2")
        val error = assertFailsWith<IllegalArgumentException> { other.stamp(event) }
        assertTrue("run-1" in error.message.orEmpty())
        assertEquals("run-1", event.runId)
        assertEquals("run-1:0", event.eventId)
        val decoded = decodeAgentEvent(encodeAgentEvent(event))
        assertFailsWith<IllegalArgumentException> { other.stamp(decoded) }
        assertEquals(0, other.stamp(AgentEvent.Token("b")).sequence)
    }

    @Test
    fun `stamping returns a copy and never changes a shared event`() {
        val shared = AgentEvent.Token("a")
        val first = AgentEventStamper("run-1").stamp(shared)
        val second = AgentEventStamper("run-2").stamp(shared)
        assertEquals("", shared.runId)
        assertEquals(0L, shared.sequence)
        assertEquals(listOf("run-1:0", "run-2:0"), listOf(first.eventId, second.eventId))
        assertEquals(shared, first)
    }

    /** A runtime that emits the same unstamped event instances on every run, as a custom runtime may. */
    private class ReusingAgent(private val events: List<AgentEvent>) : Agent<Unit>(), AgentCalls<Unit> {
        override val calls: AgentCalls<Unit> get() = this
        override fun manifest(): JsonObject = JsonObject(emptyMap())
        override suspend fun invoke(message: String, context: Unit, conversationId: String?): AgentResult =
            error("not used")
        override suspend fun <T> invokeStructuredOutput(
            message: String,
            context: Unit,
            output: StructuredOutput<T>,
            conversationId: String?,
        ): StructuredResult<T> = error("not used")
        override fun stream(message: String, context: Unit, conversationId: String?): Flow<AgentEvent> =
            events.asFlow()
        override suspend fun <T> runScope(
            context: Unit,
            events: (suspend (AgentEvent) -> Unit)?,
            block: suspend KaitRunScope<Unit>.() -> T,
        ): T = error("not used")
        override suspend fun <T> runScope(
            executionStore: ExecutionStore,
            runId: String,
            context: Unit,
            events: (suspend (AgentEvent) -> Unit)?,
            block: suspend KaitRunScope<Unit>.() -> T,
        ): T = error("not used")
    }

    @Test
    fun `the default stream with a run id numbers unstamped events and leaves the originals alone`() = runTest {
        val shared = listOf(AgentEvent.Token("a"), AgentEvent.Token("b"), AgentEvent.Completed("ab", Usage(1, 1), FinishReason.Stop))
        val agent = ReusingAgent(shared)
        val first = agent.stream("hi", Unit, "run-a", null).toList()
        val second = agent.stream("hi", Unit, "run-b", null).toList()
        assertEquals(listOf(0L, 1L, 2L), first.map { it.sequence })
        assertEquals(listOf("run-a:0", "run-a:1", "run-a:2"), first.map { it.eventId })
        assertEquals(listOf("run-b:0", "run-b:1", "run-b:2"), second.map { it.eventId })
        assertTrue(shared.all { it.runId.isEmpty() && it.sequence == 0L })
    }

    @Test
    fun `a stamper needs a run id`() {
        assertFailsWith<IllegalArgumentException> { AgentEventStamper(" ") }
    }

    @Test
    fun `streamed events carry run identity and increasing sequence`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup"),
                FakeStep.reply("done"),
            )
            maxRetries = 0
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
