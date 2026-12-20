package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalKaitApi::class)
class SaveFailureAndConsumerTest {

    private class FlakyCheckpointer(var failuresLeft: Int) : Checkpointer {
        override val versioning = CheckpointVersioning.LastWriterWins
        val saved = mutableMapOf<String, List<Message>>()
        var saveAttempts = 0
        override suspend fun load(conversationId: String): List<Message> =
            saved[conversationId] ?: emptyList()
        override suspend fun save(conversationId: String, messages: List<Message>) {
            saveAttempts++
            if (failuresLeft > 0) {
                failuresLeft--
                throw IllegalStateException("disk full")
            }
            saved[conversationId] = messages
        }
    }

    @Serializable
    private data class CityInput(val city: String)

    @Test
    fun `save failure on the first turn is a typed checkpoint error`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello")
            checkpointer = FlakyCheckpointer(failuresLeft = 1)
        }
        val error = assertFailsWith<CheckpointException> {
            agent.invoke("hi", conversationId = "c1")
        }
        assertEquals("KAIT-E106", error.code)
    }

    @Test
    fun `save failure after a tool ran reports an uncertain outcome`() = runTest {
        var toolRuns = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("booked"),
            )
            checkpointer = FlakyCheckpointer(failuresLeft = 1)
            tools {
                writeTool<CityInput>(
                    "book", "Book",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> toolRuns++; "ok" }
            }
        }
        val error = assertFailsWith<CheckpointException> {
            agent.invoke("book it", conversationId = "c1")
        }
        assertEquals(1, toolRuns)
        assertTrue(error.uncertain, "tool ran but history did not save")
    }

    @Test
    fun `failed save leaves no half-saved history for the next turn`() = runTest {
        val checkpointer = FlakyCheckpointer(failuresLeft = 1)
        val model = FakeModel.scripted("first answer", "second answer")
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
        }
        assertFailsWith<CheckpointException> { agent.invoke("one", conversationId = "c1") }
        assertEquals("second answer", agent.invoke("two", conversationId = "c1").text)
        val secondRequest = model.requests.last().messages
        assertTrue(secondRequest.none { it is Message.User && it.text == "one" })
        assertTrue(secondRequest.none { it is Message.Assistant && it.text == "first answer" })
    }

    @Test
    fun `save that fails then recovers keeps later turns working`() = runTest {
        val checkpointer = FlakyCheckpointer(failuresLeft = 1)
        val agent = createAgent {
            model = FakeModel.scripted("a", "b", "c")
            this.checkpointer = checkpointer
        }
        assertFailsWith<CheckpointException> { agent.invoke("1", conversationId = "c") }
        assertEquals("b", agent.invoke("2", conversationId = "c").text)
        assertEquals("c", agent.invoke("3", conversationId = "c").text)
        assertEquals(3, checkpointer.saveAttempts)
    }

    @Test
    fun `stream save failure throws instead of emitting Completed`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello")
            checkpointer = FlakyCheckpointer(failuresLeft = 1)
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<CheckpointException> {
            agent.stream("hi", conversationId = "c1").collect { events += it }
        }
        assertTrue(events.none { it is AgentEvent.Completed })
    }

    @Test
    fun `collector throwing on the first token stops the run`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("hello world") }
        val error = assertFailsWith<IllegalStateException> {
            agent.stream("hi").collect { event ->
                if (event is AgentEvent.Token) throw IllegalStateException("consumer gone")
            }
        }
        assertEquals("consumer gone", error.message)
    }

    @Test
    fun `collector throwing on Completed does not turn success into a saved duplicate`() = runTest {
        val checkpointer = FlakyCheckpointer(failuresLeft = 0)
        val agent = createAgent {
            model = FakeModel.scripted("hello", "again")
            this.checkpointer = checkpointer
        }
        assertFailsWith<IllegalStateException> {
            agent.stream("hi", conversationId = "c").collect { event ->
                if (event is AgentEvent.Completed) throw IllegalStateException("consumer gone")
            }
        }
        assertEquals("again", agent.invoke("next", conversationId = "c").text)
        val users = checkpointer.saved.getValue("c")
            .filterIsInstance<Message.User>().map { it.text }
        assertEquals(listOf("hi", "next"), users)
    }

    @Test
    fun `two collectors of one stream each start their own run`() = runTest {
        val model = FakeModel.scripted("one", "two")
        val agent = createAgent { this.model = model }
        val flow = agent.stream("hi")
        val first = flow.toList().filterIsInstance<AgentEvent.Completed>().single().text
        val second = flow.toList().filterIsInstance<AgentEvent.Completed>().single().text
        assertEquals("one", first)
        assertEquals("two", second)
    }

    @Test
    fun `slow collector still receives every event in order`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("a b c d") }
        val gate = CompletableDeferred<Unit>()
        val seen = async {
            val events = mutableListOf<AgentEvent>()
            agent.stream("hi").collect { event ->
                events += event
                if (events.size == 1) gate.await()
            }
            events
        }
        gate.complete(Unit)
        val events = seen.await()
        assertEquals(events.map { it.sequence }, events.indices.map { it.toLong() })
        assertTrue(events.last() is AgentEvent.Completed)
    }
}
