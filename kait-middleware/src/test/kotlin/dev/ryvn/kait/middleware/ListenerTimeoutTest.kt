@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class ListenedOrder(val id: String)

/**
 * A listener callback cut off by its own time limit, or waiting for cancelled work of its own, while nobody cancelled
 * the run: a failure of the listener like any other.
 */
class ListenerTimeoutTest {
    private enum class Fault { OwnTimeout, CancelledWork }

    private val callbacks = listOf("onRunStart", "onModelCall", "onToolCall", "onRunEnd")
    private val reported = mutableListOf<Throwable>()
    private var booked = 0

    private class Listener(private val callback: String, private val fault: Fault) : AgentListener<Unit> {
        private suspend fun send(from: String) {
            if (from != callback) return
            when (fault) {
                Fault.OwnTimeout -> withTimeout(20.milliseconds) { awaitCancellation() }
                Fault.CancelledWork -> CompletableDeferred<Unit>().apply { cancel() }.await()
            }
        }

        override suspend fun onRunStart(context: Unit) = send("onRunStart")
        override suspend fun onModelCall(call: ModelCallRecord, context: Unit) = send("onModelCall")
        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) = send("onToolCall")
        override suspend fun onRunEnd(run: RunSummary, context: Unit) = send("onRunEnd")
    }

    private fun agent(
        callback: String,
        fault: Fault,
        store: InMemoryExecutionStore? = null,
        failing: ListenerFailureBehavior = ListenerFailureBehavior.Continue,
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel.ofSteps(FakeStep.toolCall("book", """{"id":"o-7"}"""), FakeStep.reply("done"))
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<ListenedOrder>(
                "book", "Books an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "book:${input.id}" },
            ) { input, _, _ ->
                booked++
                "booked ${input.id}"
            }
        }
        middleware { use(listenerMiddleware(Listener(callback, fault), failing, onListenerError = { reported += it })) }
    }

    @Test
    fun `a listener cut off by its own time limit changes nothing in the run and is reported`() = runTest {
        for (fault in Fault.entries) {
            for (callback in callbacks) {
                val name = "$callback $fault"
                reported.clear()
                val events = mutableListOf<AgentEvent>()

                agent(callback, fault).stream("go", Unit).collect { events += it }

                assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text, name)
                assertEquals(ToolCallOutcome.Completed, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome, name)
                assertTrue(reported.isNotEmpty() && reported.all { it is CancellationException }, "$name: $reported")
                assertEquals(fault == Fault.OwnTimeout, reported.first() is TimeoutCancellationException, name)
            }
        }
    }

    @Test
    fun `a write whose listener was cut off is recorded completed in its turn`() = runTest {
        for (fault in Fault.entries) {
            booked = 0
            val store = InMemoryExecutionStore()

            assertIs<Turn.Completed>(agent("onToolCall", fault, store).start("go", Unit, "r1", owner = null), "$fault")

            assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:0", 0)), "$fault")
            assertEquals(1, booked, "$fault")
        }
    }

    @Test
    fun `a listener that may fail the run fails it with its time limit, not with a cancellation`() = runTest {
        for (fault in Fault.entries) {
            for (callback in callbacks) {
                val thrown = runCatching { agent(callback, fault, failing = ListenerFailureBehavior.Throw).invoke("go", Unit) }.exceptionOrNull()

                assertFalse(thrown == null || thrown is CancellationException, "$callback $fault: $thrown")
                assertTrue(generateSequence(thrown) { it.cause }.any { it is CancellationException }, "$callback $fault: $thrown")
            }
        }
    }
}
