package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
private data class ItemInput(val item: String)

class ParallelToolEffectsTest {

    /** First model turn asks for every call in [calls] at once; the next turn answers "done". */
    private fun oneStep(vararg calls: Pair<String, String>) = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
            ModelResponse(
                Message.Assistant(
                    "",
                    calls.mapIndexed { index, (name, item) ->
                        ToolCall("call_$index", name, buildJsonObject { put("item", item) })
                    },
                ),
                Usage(1, 1),
                FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
        }
    }

    private class Overlap {
        private val active = AtomicInteger()
        val peak = AtomicInteger()

        suspend fun write(): String {
            val now = active.incrementAndGet()
            peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            delay(100)
            active.decrementAndGet()
            return "written"
        }
    }

    private fun twoWrites(overlap: Overlap) = createAgent {
        model = oneStep("book" to "room-1", "book" to "room-2")
        maxRetries = 0
        tools {
            writeTool<ItemInput>("book", "Book a room", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                overlap.write()
            }
        }
    }

    /** A parallel write fails after its sibling started; the failure cancels the in-flight write. */
    private fun writeBesideFailingRead() = createAgent {
        val writeStarted = CompletableDeferred<Unit>()
        model = oneStep("book" to "room-1", "cancel" to "room-1")
        maxRetries = 0
        throwOnToolError = true
        tools {
            writeTool<ItemInput>(
                "book", "Book a room",
                allow = { _, _ -> ToolDecision.Allow }, parallel = true,
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, _ ->
                writeStarted.complete(Unit)
                awaitCancellation()
            }
            writeTool<ItemInput>(
                "cancel", "Cancel a room",
                allow = { _, _ -> ToolDecision.Allow }, parallel = true,
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, _ ->
                writeStarted.await()
                throw ToolException("cancel", "cancel service down")
            }
        }
    }

    private suspend fun SimpleAgent.writeOutcome(): ToolCallOutcome {
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<ToolException> { stream("go").collect { events += it } }
        return events.filterIsInstance<AgentEvent.ToolFinished>().single { it.name == "book" }.outcome
    }

    @Test
    fun `a failing read does not cancel or fail its parallel sibling reads`() = runTest {
        val agent = createAgent {
            model = oneStep("lookup" to "a", "lookup" to "bad", "lookup" to "c")
            maxRetries = 0
            tools {
                readTool<ItemInput>("lookup", "Look up an item") { input ->
                    if (input.item == "bad") throw IllegalStateException("lookup service down")
                    delay(100)
                    "found ${input.item}"
                }
            }
        }

        val events = agent.stream("go").toList()

        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().associate { it.id to it.outcome }
        assertEquals(
            mapOf(
                "call_0" to ToolCallOutcome.Completed,
                "call_1" to ToolCallOutcome.Failed,
                "call_2" to ToolCallOutcome.Completed,
            ),
            finished,
        )
        assertEquals("done", (events.last() as AgentEvent.Completed).text)
    }

    @Test
    fun `two write calls in one step run one after another by default`() = runTest {
        val overlap = Overlap()
        twoWrites(overlap).invoke("book both")
        assertEquals(1, overlap.peak.get())
    }

    @Test
    fun `write calls declared parallel may overlap`() = runTest {
        val overlap = Overlap()
        val agent = createAgent {
            model = oneStep("book" to "room-1", "book" to "room-2")
            maxRetries = 0
            tools {
                writeTool<ItemInput>(
                    "book", "Book a room",
                    allow = { _, _ -> ToolDecision.Allow },
                    parallel = true,
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ -> overlap.write() }
            }
        }
        agent.invoke("book both")
        assertEquals(2, overlap.peak.get())
    }

    @Test
    fun `a started write cancelled by a failing sibling is reported as unknown, not as cancelled`() = runTest {
        // The write may have reached the external system; Cancelled would read as "did not happen".
        assertEquals(ToolCallOutcome.Unknown, writeBesideFailingRead().writeOutcome())
    }
}
