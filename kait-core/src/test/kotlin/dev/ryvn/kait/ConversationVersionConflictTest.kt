package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class SeatInput(val seat: String)

class ConversationVersionConflictTest {

    private class Race {
        val booked = AtomicInteger()
        private val started = AtomicInteger()
        private val bothLoaded = CompletableDeferred<Unit>()

        /** Holds each run at its first model call until both runs have loaded the same saved history. */
        suspend fun arrive() {
            if (started.incrementAndGet() == 2) bothLoaded.complete(Unit)
            bothLoaded.await()
        }
    }

    /** Each run books a seat (a side effect), then answers. */
    private fun agent(race: Race, checkpointer: Checkpointer) = createAgent {
        model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolResult }) {
                race.arrive()
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_1", "book", buildJsonObject { put("seat", "7A") }))),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("booked"), Usage(1, 1), FinishReason.Stop)
            }
        }
        retries = 0
        this.checkpointer = checkpointer
        tools {
            writeTool<SeatInput>("book", "Book a seat", allow = { _, _ -> ToolDecision.Allow }) { _ ->
                race.booked.incrementAndGet()
                "booked"
            }
        }
    }

    private class Outcome(val failures: List<Throwable>, val savedTurns: List<String>)

    /** Two agents sharing one store run a turn each on conversation c1 from the same loaded version. */
    private suspend fun TestScope.twoAgentsOnOneVersion(race: Race): Outcome {
        val checkpointer = InMemoryCheckpointer()
        val first = async { runCatching { agent(race, checkpointer).invoke("first", "c1") } }
        val second = async { runCatching { agent(race, checkpointer).invoke("second", "c1") } }
        val failures = listOf(first.await(), second.await()).mapNotNull { it.exceptionOrNull() }
        val turns = checkpointer.load("c1").filterIsInstance<Message.User>().map { it.text }
        return Outcome(failures, turns)
    }

    @Test
    @Ignore("The conversation store has no version, so a concurrent save from a stale version silently overwrites instead of raising a conflict.")
    fun `two agents saving from one conversation version get an explicit conflict and no run is redone`() = runTest {
        val race = Race()
        val outcome = twoAgentsOnOneVersion(race)
        assertEquals(2, race.booked.get(), "each run books once; resolving the conflict must not re-run either")
        assertTrue(
            outcome.failures.isNotEmpty() || outcome.savedTurns.containsAll(listOf("first", "second")),
            "a stale save was accepted silently; saved turns: ${outcome.savedTurns}",
        )
        outcome.failures.forEach { assertIs<KaitException>(it) }
    }

    @Test
    fun `current behaviour - two agents on one conversation version, the last save wins and the other turn is dropped`() = runTest {
        val race = Race()
        val outcome = twoAgentsOnOneVersion(race)
        assertEquals(2, race.booked.get())
        assertEquals(emptyList(), outcome.failures)
        assertEquals(1, outcome.savedTurns.size, "saved turns: ${outcome.savedTurns}")
    }
}
