@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A step without a known outcome says whether the call that throws made it, and when the lease of its start ends. */
class UnknownOutcomeSignalTest {
    @Serializable
    private data class Payment(val order: String)

    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val step = StepKey("tool-call:0:0", 0)
    private var payments = 0

    /** A new agent over [store], as a new process would build it; its payment gets no answer. */
    private fun agent(): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))))
            }
        }
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Payment>(
                "pay", "Pays an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
            ) { _, _, _ ->
                payments++
                throw IOException("connection reset")
            }
        }
    }

    private suspend fun recordedLease(): Instant {
        val started = store.loadRun("r1")!!.stepRecord(step) as StepRecord.Started
        return Instant.parse(started.intent!!.jsonObject.getValue("leaseUntil").jsonPrimitive.content)
    }

    private fun assertUnknown(conflict: ExecutionConflictException) {
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict.reason)
        assertEquals(RunOutcome.UnknownOutcome, conflict.outcome)
        assertTrue("Never record a failure on a first \"not found\"" in conflict.message!!, conflict.message)
    }

    @Test
    fun `the turn that made the call says at once that it may still be in flight`() = runBlocking {
        val conflict = assertFailsWith<ExecutionConflictException> { agent().start("Pay", Unit, "r1", owner = null) }

        assertUnknown(conflict)
        assertTrue(conflict.startedHere)
        assertEquals(recordedLease(), conflict.leaseUntil)
        assertTrue(store.now().isBefore(conflict.leaseUntil), "the lease of the call is still live")
        assertTrue("may still be in flight" in conflict.message!!, conflict.message)
    }

    @Test
    fun `another process gets the lease end, and after it no word of a call in flight`() = runBlocking {
        assertFailsWith<ExecutionConflictException> { agent().start("Pay", Unit, "r1", owner = null) }
        val leaseUntil = recordedLease()

        val running = assertFailsWith<ExecutionConflictException> { agent().resume("r1", Unit, owner = null) }
        clock.set(leaseUntil)
        val unknown = assertFailsWith<ExecutionConflictException> { agent().resume("r1", Unit, owner = null) }

        assertEquals(ExecutionConflictReason.StepRunning, running.reason)
        assertFalse(running.startedHere)
        assertEquals(leaseUntil, running.leaseUntil)
        assertUnknown(unknown)
        assertFalse(unknown.startedHere)
        assertEquals(leaseUntil, unknown.leaseUntil)
        assertFalse("in flight" in unknown.message!!, unknown.message)
        assertTrue(leaseUntil.toString() in unknown.message!!, unknown.message)
        assertEquals(1, payments)
    }

    @Test
    fun `a run that is not finished over a started step names the lease that may still be live`() = runBlocking {
        assertFailsWith<ExecutionConflictException> { agent().start("Pay", Unit, "r1", owner = null) }

        val conflict = assertFailsWith<ExecutionConflictException> { store.finishRun("r1") }

        assertUnknown(conflict)
        assertFalse(conflict.startedHere)
        assertEquals(recordedLease(), conflict.leaseUntil)
    }

    @Test
    fun `a durable step records no lease, and only the scope that ran it knows it started it`() = runBlocking {
        val step = StepKey("pay", 1)
        lateinit var again: ExecutionConflictException
        agent().runScope(store, "r1", Unit) {
            val pay: suspend () -> String = {
                durableStep<String>("pay", 1, boundTo = "order-7") { throw IOException("connection reset") }
            }
            assertFailsWith<UnknownToolOutcomeException> { pay() }
            again = assertFailsWith<ExecutionConflictException> { pay() }
        }
        val elsewhere = assertFailsWith<ExecutionConflictException> {
            agent().runScope(store, "r1", Unit) { durableStep<String>("pay", 1, boundTo = "order-7") { "paid" } }
        }

        for (conflict in listOf(again, elsewhere)) {
            assertUnknown(conflict)
            assertEquals(step, conflict.step)
            assertNull(conflict.leaseUntil)
        }
        assertTrue(again.startedHere)
        assertTrue("may still be in flight" in again.message!!, again.message)
        assertFalse(elsewhere.startedHere)
        assertTrue("Kait cannot tell here who started it" in elsewhere.message!!, elsewhere.message)
    }
}
