package dev.ryvn.kait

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
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

@Serializable
private data class ItemInput(val item: String)

class ParallelToolEffectsTest {

    /** First model turn asks for every call in [calls] at once; the next turn answers "done". */
    private fun oneStep(vararg calls: Pair<String, String>) = FakeModel { request ->
        if (request.messages.none { it is Message.ToolResult }) {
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
        retries = 0
        tools {
            writeTool<ItemInput>("book", "Book a room", allow = { _, _ -> ToolDecision.Allow }) { _ ->
                overlap.write()
            }
        }
    }

    /** A read fails after the write started; the failure ends the run and cancels the in-flight write. */
    private fun writeBesideFailingRead() = createAgent {
        val writeStarted = CompletableDeferred<Unit>()
        model = oneStep("book" to "room-1", "lookup" to "room-1")
        retries = 0
        throwOnToolError = true
        tools {
            writeTool<ItemInput>("book", "Book a room", allow = { _, _ -> ToolDecision.Allow }) { _ ->
                writeStarted.complete(Unit)
                awaitCancellation()
            }
            readTool<ItemInput>("lookup", "Look up a room") { _ ->
                writeStarted.await()
                throw IllegalStateException("lookup service down")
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
            retries = 0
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
    @Ignore("Write tools in one model step still run in parallel; the serial-by-default write policy does not exist yet.")
    fun `two write calls in one step run one after another by default`() = runTest {
        val overlap = Overlap()
        twoWrites(overlap).invoke("book both")
        assertEquals(1, overlap.peak.get())
    }

    @Test
    fun `current behaviour - two write calls in one step run in parallel`() = runTest {
        val overlap = Overlap()
        twoWrites(overlap).invoke("book both")
        assertEquals(2, overlap.peak.get())
    }

    @Test
    @Ignore("A started write that a sibling failure cancels is reported as Cancelled; the Unknown effect outcome does not exist yet.")
    fun `a started write cancelled by a failing sibling is reported as unknown, not as cancelled`() = runTest {
        // The decided outcome is Unknown: the write may have reached the external system.
        // Cancelled reads as "did not happen", which is the rolled-back misjudgement this test forbids.
        val outcome = writeBesideFailingRead().writeOutcome()
        assertNotEquals(ToolCallOutcome.Cancelled, outcome)
    }

    @Test
    fun `current behaviour - a started write cancelled by a failing sibling is reported as Cancelled`() = runTest {
        assertEquals(ToolCallOutcome.Cancelled, writeBesideFailingRead().writeOutcome())
    }
}
