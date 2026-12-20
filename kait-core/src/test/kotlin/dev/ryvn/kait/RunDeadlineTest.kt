@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class DeadlineOrder(val item: String)

class RunDeadlineTest {

    private class Ends : AgentMiddleware<Unit> {
        val ends = CopyOnWriteArrayList<RunEnd>()

        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState {
            ends += end
            return state
        }
    }

    private var toolCancelled = false
    private var modelCancelled = false

    private suspend fun hang(): Nothing {
        try {
            awaitCancellation()
        } finally {
            modelCancelled = true
        }
    }

    private fun writer(timeout: Duration?, ends: Ends = Ends()) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("create_order", buildJsonObject { put("item", "salt") }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        this.timeout = timeout
        middleware { use(ends) }
        tools {
            writeTool<DeadlineOrder>("create_order", "Create an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                try {
                    awaitCancellation()
                } finally {
                    toolCancelled = true
                }
            }
        }
    }

    private fun scopeAgent(timeout: Duration? = 5.seconds) = createAgent {
        model = FakeModel { _ -> hang() }
        maxRetries = 0
        this.timeout = timeout
    }

    private suspend fun TestScope.timesOutAt(millis: Long, block: suspend () -> Unit): KaitTimeoutException {
        val start = testScheduler.currentTime
        val error = assertFailsWith<KaitTimeoutException> { block() }
        assertEquals(millis, testScheduler.currentTime - start)
        assertEquals("KAIT-E103", error.code)
        assertEquals(false, error.perModelCall)
        return error
    }

    @Test
    fun `a write in flight on a stream nested in a run scope is reported unknown, as the plain loop reports it`() = runTest {
        val loopEvents = mutableListOf<AgentEvent>()
        timesOutAt(5_000) { writer(5.seconds).stream("go").toList(loopEvents) }
        val loopOutcome = loopEvents.filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(ToolCallOutcome.Unknown, loopOutcome)

        toolCancelled = false
        val events = mutableListOf<AgentEvent>()
        val error = timesOutAt(5_000) {
            scopeAgent().runScope { writer(60.seconds).stream("go").toList(events) }
        }
        assertEquals(5.seconds, error.timeout)
        assertTrue(toolCancelled, "the write in flight was not cancelled")
        assertEquals(loopOutcome, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
    }

    @Test
    fun `a run nested in a run scope without its own timeout ends Failed with the scope timeout`() = runTest {
        val ends = Ends()
        val error = timesOutAt(5_000) {
            scopeAgent().runScope { writer(null, ends).invoke("go") }
        }
        assertEquals(5.seconds, error.timeout)
        assertTrue(toolCancelled, "the write in flight was not cancelled")
        val end = assertIs<RunEnd.Failed>(ends.ends.single())
        assertEquals(5.seconds, assertIs<KaitTimeoutException>(end.error).timeout)
    }

    @Test
    fun `nested invokes get the time left in the run scope, not a fresh timeout each`() = runTest {
        var calls = 0
        val executor = createAgent {
            model = FakeModel { _ ->
                calls++
                if (calls == 1) delay(3.seconds) else hang()
                ModelResponse(Message.Assistant("done"), Usage(1, 1))
            }
            maxRetries = 0
            timeout = 60.seconds
        }
        timesOutAt(5_000) {
            scopeAgent().runScope {
                executor.invoke("first")
                executor.invoke("second")
            }
        }
        assertEquals(2, calls)
        assertTrue(modelCancelled, "the model call in flight was not cancelled")
    }

    @Test
    fun `a nested run whose own timeout is shorter still times out on its own and the scope continues`() = runTest {
        val executor = createAgent {
            model = FakeModel { _ -> hang() }
            maxRetries = 0
            timeout = 1.seconds
        }
        val start = testScheduler.currentTime
        val result = scopeAgent().runScope {
            val error = assertFailsWith<KaitTimeoutException> { executor.invoke("go") }
            assertEquals(1.seconds, error.timeout)
            "fallback"
        }
        assertEquals("fallback", result)
        assertEquals(1_000, testScheduler.currentTime - start)
    }

    @Test
    fun `a child scope shares the run scope deadline`() = runTest {
        timesOutAt(5_000) {
            scopeAgent().runScope { childScope { model.ask("x") } }
        }
        assertTrue(modelCancelled, "the model call in flight was not cancelled")
    }

    @Test
    fun `a write called directly in a run scope is cancelled at the deadline`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            timeout = 5.seconds
            tools {
                writeTool<DeadlineOrder>("create_order", "Create an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    try {
                        awaitCancellation()
                    } finally {
                        toolCancelled = true
                    }
                }
            }
        }
        timesOutAt(5_000) {
            agent.runScope { tools.call(ToolCall("order", "create_order", buildJsonObject { put("item", "salt") }), step = 0, index = 0) }
        }
        assertTrue(toolCancelled, "the write in flight was not cancelled")
    }

    @Test
    fun `a run scope nested in another is bounded by the enclosing deadline`() = runTest {
        val events = mutableListOf<AgentEvent>()
        val error = timesOutAt(5_000) {
            scopeAgent().runScope {
                scopeAgent(timeout = null).runScope { writer(60.seconds).stream("go").toList(events) }
            }
        }
        assertEquals(5.seconds, error.timeout)
        assertEquals(ToolCallOutcome.Unknown, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)

        timesOutAt(5_000) {
            scopeAgent().runScope { scopeAgent(timeout = 60.seconds).runScope { delay(60.seconds) } }
        }
    }

    @Test
    fun `a strategy that catches a nested timeout is still stopped at the deadline`() = runTest {
        var continued = false
        timesOutAt(5_000) {
            scopeAgent().runScope {
                assertFailsWith<KaitTimeoutException> { writer(null).invoke("go") }
                continued = true
                delay(60.seconds)
            }
        }
        assertTrue(continued)
    }
}
