@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.hours

/** A call that the code of the test makes, wrapped in one line: `actBlocking(key) { ... }`, and `act(key) { ... }` when it suspends. */
class WrappedCallTest {
    private data class Receipt(val number: Int)

    @Test
    fun `it returns what the block returns and counts one effect`() = runTest {
        val system = CountingSystem()
        assertEquals(Receipt(7), system.actBlocking("refund o1") { Receipt(7) })
        assertEquals(8, system.act("refund o2") { 8 })
        assertEquals(null, system.actBlocking<String?>("refund o3") { null })
        assertEquals(listOf("refund o1", "refund o2", "refund o3"), system.effects)
        assertEquals("Receipt(number=7)", system.find("refund o1"))
        assertEquals("booked", system.act("room 1", "booked"))
    }

    @Test
    fun `a block that throws made no effect`() {
        val system = CountingSystem()
        assertFailsWith<IllegalStateException> { system.actBlocking("refund o1") { error("the card is closed") } }
        assertEquals(emptyList(), system.effects)
        assertEquals(listOf("refund o1"), system.calls)
    }

    @Test
    fun `the faults that a test asks for come to a wrapped call too`() {
        val system = CountingSystem()
        var ran = 0
        system.failNext(IOException("no route"))
        assertFailsWith<IOException> { system.actBlocking("refund o1") { ran++ } }
        assertEquals(0, ran)
        system.loseNextAnswer()
        assertFailsWith<IOException> { system.actBlocking("refund o1") { ran++ } }
        assertEquals(1, ran)
        assertEquals(listOf("refund o1"), system.effects)

        system.hangNext()
        var ended: Throwable? = null
        val caller = thread { ended = runCatching { system.actBlocking("refund o1") { ran++ } }.exceptionOrNull() }
        caller.interrupt()
        caller.join()
        assertEquals("InterruptedException", ended!!::class.simpleName)
        assertEquals(1, ran)
    }

    @Test
    fun `a blank key is refused with what to pass`() {
        val refused = assertFailsWith<IllegalArgumentException> { CountingSystem().actBlocking(" ") { 1 } }
        assertContains(refused.message.orEmpty(), "CountingSystem.actBlocking got a blank key. Pass the idempotency key that the call sends")
    }

    @Serializable
    private data class Order(val id: String)

    private class Desk(private val store: ExecutionStore, system: CountingSystem) {
        private val agent = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("refund", """{"id":"o1"}"""), FakeStep.reply("Refunded."))
            executionStore = store
            tools {
                writeTool<Order>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> "refund ${order.id}" }) { _, _, key ->
                    system.act(key) { "refunded" }
                }
            }
        }

        suspend fun refund(): String {
            val turn = if (store.loadRun("r1") == null) agent.start("Refund o1.", runId = "r1", owner = null) else agent.resume("r1", owner = null)
            return turn::class.simpleName.orEmpty()
        }
    }

    @Test
    fun `verifyWrites stops around a wrapped call and loses its answer and says what it leaves out`() = runTest {
        var report = ""
        val histories = listOf("stop-before@act#1", "stop-after@act#1", "lost@act#1")
        for (history in histories) {
            verifyWritesIn(
                null, { clock -> InMemoryExecutionStore(clock = clock) }, { Desk(store, system) }, 24.hours, listOf(history), budget = 0,
                print = { report += it }, replayVariable = null,
            ) { call("refund") { it.refund() } }
            assertContains(report, "The history, $history:")
        }
        assertContains(report, "a call in act(key) { } or actBlocking(key) { } that never arrives, is never answered or takes effect late")
        assertFalse("effects only" in report, report)
    }

    @Test
    fun `searchMoves loses the answer of a wrapped call`() = runTest {
        val report = searchMovesIn(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = {
                createAgent {
                    model = this@searchMovesIn.model
                    executionStore = store
                    tools {
                        writeTool<Order>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> order.id }) { _, _, key ->
                            system.act(key) { "refunded" }
                        }
                    }
                }
            },
            seeds = mapOf("id" to listOf("o1")),
            depth = 3,
        ) {
            request { agent, n -> agent.start("Refund o1.", runId = "request-$n", owner = null) }
            rule("a refund that the bank has is stored as completed") { held.all { it.outcome == ToolCallOutcome.Completed } }
        }
        assertEquals("a refund that the bank has is stored as completed", report.found.single().rule)
        assertContains(report.found.single().replay, "lost")
    }
}
