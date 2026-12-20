package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
            if (request.messages.none { it is Message.ToolOutput }) {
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
        maxRetries = 0
        this.checkpointer = checkpointer
        tools {
            writeTool<SeatInput>("book", "Book a seat", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                race.booked.incrementAndGet()
                "booked"
            }
        }
    }

    private class Outcome(val failures: List<Throwable>, val savedTurns: List<String>)

    /** Two agents sharing one store run a turn each on conversation c1 from the same loaded version. */
    private suspend fun TestScope.twoAgentsOnOneVersion(
        race: Race,
        checkpointer: Checkpointer = InMemoryCheckpointer(),
    ): Outcome {
        val first = async { runCatching { agent(race, checkpointer).invoke("first", "c1") } }
        val second = async { runCatching { agent(race, checkpointer).invoke("second", "c1") } }
        val failures = listOf(first.await(), second.await()).mapNotNull { it.exceptionOrNull() }
        val turns = checkpointer.load("c1").filterIsInstance<Message.User>().map { it.text }
        return Outcome(failures, turns)
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `two agents saving from one conversation version get an explicit conflict and no run is redone`() = runTest {
        val race = Race()
        val outcome = twoAgentsOnOneVersion(race)
        assertEquals(2, race.booked.get(), "each run books once; resolving the conflict must not re-run either")
        assertEquals(1, outcome.failures.size, "exactly one run loses; failures: ${outcome.failures}")
        val conflict = assertIs<ConversationVersionConflictException>(outcome.failures.single())
        assertEquals("KAIT-E124", conflict.code)
        assertEquals(1, outcome.savedTurns.size, "the winner's turn is kept intact; saved turns: ${outcome.savedTurns}")
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `two agents on one version of a versioned store - the stale save fails and no run is redone`() = runTest {
        val race = Race()
        val outcome = twoAgentsOnOneVersion(race, ConversationStoreCheckpointer(InMemoryConversationStore()))
        assertEquals(2, race.booked.get(), "each run books once; the conflict must not re-run either")
        assertEquals(1, outcome.failures.size, "exactly one run loses; failures: ${outcome.failures}")
        assertIs<ConversationVersionConflictException>(outcome.failures.single())
        assertEquals(1, outcome.savedTurns.size, "the winner's turn is kept intact; saved turns: ${outcome.savedTurns}")
    }


}
