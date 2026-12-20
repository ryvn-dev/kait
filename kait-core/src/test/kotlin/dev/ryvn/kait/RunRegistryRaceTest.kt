@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RunRegistryRaceTest {
    private fun textAgent(gate: CompletableDeferred<Unit>? = null, calls: AtomicInteger = AtomicInteger()): Agent<Unit> {
        val model = FakeModel {
            calls.incrementAndGet()
            gate?.await()
            ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
        }
        return createAgent {
            this.model = model
            maxRetries = 0
        }
    }

    @Test
    fun `many coroutines starting one id execute the turn exactly once`() = runTest {
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val runs = RunRegistry(textAgent(gate, calls), backgroundScope)

        val starts = (1..32).map { async { runs.start("hello", null, Unit, "race-1") } }.awaitAll()
        runCurrent()
        gate.complete(Unit)
        val events = runs.observe("race-1")!!.toList()

        assertEquals(1, starts.count { it })
        assertEquals(31, starts.count { !it })
        assertEquals(1, calls.get())
        assertEquals(1, events.count { it is AgentEvent.Completed })
    }

    @Test
    fun `cancel racing completion has one terminal outcome and never both`() = runTest {
        repeat(20) { round ->
            val gate = CompletableDeferred<Unit>()
            val runs = RunRegistry(textAgent(gate), backgroundScope)
            runs.start("hello", null, Unit, "race-$round")
            runCurrent()
            val canceller = async { runs.cancel("race-$round") }
            gate.complete(Unit)
            val cancelled = canceller.await()
            val failure = runCatching { runs.observe("race-$round")!!.toList() }.exceptionOrNull()
            if (cancelled) {
                assertIs<RunCancelledException>(failure, "round $round")
            } else {
                assertEquals(null, failure, "round $round")
            }
            assertFalse(runs.cancel("race-$round"))
        }
    }

    @Test
    fun `an observer joining exactly at the terminal event sees it once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val runs = RunRegistry(textAgent(gate), backgroundScope)
        runs.start("hello", null, Unit, "terminal-1")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        val all = runs.observe("terminal-1")!!.toList()
        val lastSequence = all.last().sequence
        val atTerminal = runs.observe("terminal-1", fromSequence = lastSequence)!!.toList()
        assertEquals(1, atTerminal.size)
        assertIs<AgentEvent.Completed>(atTerminal.single())
        assertEquals(emptyList(), runs.observe("terminal-1", fromSequence = lastSequence + 1)!!.toList())
    }

    @Test
    fun `a slow observer of a fast run gets every kept event in order`() = runTest {
        val runs = RunRegistry(textAgent(), backgroundScope, maxEventsPerRun = 64)
        runs.start("hello", null, Unit, "fast-1")
        val seen = mutableListOf<AgentEvent>()
        val slow = launch {
            runs.observe("fast-1")!!.collect { event ->
                seen += event
                advanceTimeBy(1.seconds)
            }
        }
        slow.join()
        assertEquals((0L until seen.size).toList(), seen.map { it.sequence })
        assertIs<AgentEvent.Completed>(seen.last())
    }

    @Test
    fun `retention expiry forgets the run and the same id starts fresh`() = runTest {
        val calls = AtomicInteger()
        val runs = RunRegistry(textAgent(calls = calls), backgroundScope, retention = 10.seconds)
        assertTrue(runs.start("hello", null, Unit, "again-1"))
        runCurrent()
        assertFalse(runs.start("hello", null, Unit, "again-1"))
        advanceTimeBy(11.seconds)
        runCurrent()
        assertEquals(null, runs.observe("again-1"))
        assertTrue(runs.start("hello", null, Unit, "again-1"))
        runCurrent()
        assertEquals(2, calls.get())
    }

    @Test
    fun `maxRuns refuses when every held run is unfinished`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val runs = RunRegistry(textAgent(gate), backgroundScope, maxRuns = 2)
        assertTrue(runs.start("hello", null, Unit, "a"))
        assertTrue(runs.start("hello", null, Unit, "b"))
        val refused = assertFailsWith<RunCapacityException> { runs.start("hello", null, Unit, "c") }
        assertEquals("KAIT-E131", refused.code)
        assertEquals("c", refused.runId)
        assertEquals(2, refused.maxRuns)
        gate.complete(Unit)
        runCurrent()
        assertTrue(runs.start("hello", null, Unit, "c"))
    }
}
