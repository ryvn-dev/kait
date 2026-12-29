@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@kotlinx.serialization.Serializable
private class PingInput

/** Durable steps of a run scope opened under a run lease, on the in-memory store with short leases. */
class DurableStepLeaseTest {
    private val calls = AtomicInteger()

    private val agent = createAgent<Unit> {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            readTool<PingInput>("ping", "Answers pong") { _ ->
                calls.incrementAndGet()
                "pong"
            }
        }
    }

    private val ping = ToolCall("call_1", "ping", buildJsonObject { })

    private fun store(watchdogMillis: Long = 59_000, renewMillis: Long = 10_000) = InMemoryExecutionStore().apply {
        leaseTiming = LeaseTiming(60_000, renewMillis.milliseconds, watchdogMillis.milliseconds)
    }

    @Test
    fun `a step an earlier lease left started is unknown to the next lease and never entered`() = runBlocking {
        val store = store()
        val inside = CompletableDeferred<Unit>()
        val worker = launch(Dispatchers.Default) {
            store.withRunLease("crash") {
                agent.runScope(store, "crash", Unit) {
                    durableStep<String>("charge", 1, boundTo = "charge") {
                        calls.incrementAndGet()
                        inside.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
        }
        inside.await()
        worker.cancel()
        worker.join()
        val unknown = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("crash") {
                agent.runScope(store, "crash", Unit) { durableStep<String>("charge", 1, boundTo = "charge") { calls.incrementAndGet(); "again" } }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(1, calls.get())
        assertEquals(2L, store.leaseState("crash")!!.first)
    }

    @Test
    fun `an operator reconciles a step under a later lease, and the step then replays with no block run`() = runBlocking {
        val store = store()
        val inside = CompletableDeferred<Unit>()
        val worker = launch(Dispatchers.Default) {
            store.withRunLease("recover") {
                agent.runScope(store, "recover", Unit) {
                    durableStep<String>("charge", 1, boundTo = "charge") { calls.incrementAndGet(); inside.complete(Unit); awaitCancellation() }
                }
            }
        }
        inside.await()
        worker.cancel()
        worker.join()
        val outsider = assertFailsWith<ExecutionConflictException> {
            store.completeStep("recover", StepKey("charge", 1), confirmed, store.loadRun("recover")!!.run.version)
        }
        assertEquals(ExecutionConflictReason.StaleVersion, outsider.reason)
        store.withRunLease("recover") {
            store.completeStep("recover", StepKey("charge", 1), confirmed, store.loadRun("recover")!!.run.version)
        }
        val replayed = store.withRunLease("recover") {
            agent.runScope(store, "recover", Unit) { durableStep<String>("charge", 1, boundTo = "charge") { calls.incrementAndGet(); "again" } }
        }
        assertEquals("charged at the bank", replayed)
        assertEquals(1, calls.get())
    }

    private val confirmed = buildJsonObject { put("v", 1); put("result", "charged at the bank") }

    @Test
    fun `a lost lease cancels the step, leaves it started and the caller gets KAIT-E126`() = runBlocking<Unit> {
        val store = store(watchdogMillis = 300, renewMillis = 60_000)
        val lost = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("lost") {
                agent.runScope(store, "lost", Unit) {
                    durableStep<String>("wait", 1, boundTo = "wait") { awaitCancellation() }
                }
            }
        }
        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertNull(lost.expectedVersion)
        assertIs<StepRecord.Started>(store.loadRun("lost")!!.stepRecord(StepKey("wait", 1)))
    }

    @Test
    fun `an effect that lands after the lease was lost is waited for, cannot be recorded and is not made again`() = runBlocking<Unit> {
        val store = store(watchdogMillis = 300, renewMillis = 60_000)
        val bank = CountingSystem()
        val charge = StepKey("charge", 1)
        val leaseReturned = CompletableDeferred<Unit>()
        val stale = CompletableDeferred<Throwable?>()
        var returnedEarly: Boolean? = null
        suspend fun landLate() = withContext(NonCancellable) {
            bank.act("charge-1", "charged at the bank")
            val record = runCatching { store.completeStep("late", charge, confirmed, store.loadRun("late")!!.run.version) }
            returnedEarly = withTimeoutOrNull(200.milliseconds) { leaseReturned.await() } != null
            stale.complete(record.exceptionOrNull())
        }
        suspend fun chargeInChild(): String = coroutineScope {
            launch { try { awaitCancellation() } finally { landLate() } }
            awaitCancellation()
        }
        suspend fun charged(block: suspend () -> String): String =
            store.withRunLease("late") { agent.runScope(store, "late", Unit) { durableStep<String>("charge", 1, boundTo = "charge") { block() } } }

        val lost = withTimeout(30.seconds) {
            assertFailsWith<ExecutionConflictException> {
                try {
                    charged { chargeInChild() }
                } finally {
                    leaseReturned.complete(Unit)
                }
            }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertTrue(stale.isCompleted, "the step's child had not ended when withRunLease returned")
        assertEquals(false, returnedEarly, "withRunLease returned before the step's child ended")
        assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(stale.await()).reason)
        assertIs<StepRecord.Started>(store.loadRun("late")!!.stepRecord(charge))
        assertEquals(1, bank.effects.size)

        val unknown = assertFailsWith<ExecutionConflictException> { charged { bank.act("charge-1") } }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(1, bank.effects.size, "the charge was made again")
        assertEquals(2L, store.leaseState("late")!!.first)
    }

    @Test
    fun `a lease lost between two attempts of a retried step ends the retries and leaves it started`() = runBlocking<Unit> {
        val store = store()
        val policy = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds)
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            store.withRunLease("retry") {
                agent.runScope(store, "retry", Unit) {
                    durableStep<String>("charge", 1, boundTo = "charge", retry = policy) {
                        calls.incrementAndGet()
                        store.endLease("retry")
                        throw IOException("reset")
                    }
                }
            }
        }
        val lost = assertIs<ExecutionConflictException>(unknown.cause)
        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertIs<IOException>(lost.suppressed.single())
        assertEquals(1, calls.get())
        assertIs<StepRecord.Started>(store.loadRun("retry")!!.stepRecord(StepKey("charge", 1)))
    }

    @Test
    fun `after the lease ended on the store no recorded result is returned and no tool is called`() = runBlocking {
        val store = store()
        val failures = store.withRunLease("ended") {
            agent.runScope(store, "ended", Unit) {
                durableStep<String>("first", 1, boundTo = "first") { "done" }
                store.endLease("ended")
                listOf(
                    assertFailsWith<ExecutionConflictException> { durableStep<String>("first", 1, boundTo = "first") { "again" } },
                    assertFailsWith<ExecutionConflictException> { tools.call(ping, 0, 0) },
                )
            }
        }
        failures.forEach { assertEquals(ExecutionConflictReason.StaleVersion, it.reason) }
        assertEquals(0, calls.get())
    }

    @Test
    fun `a scope kept past its lease does not borrow the next lease`() = runBlocking {
        val store = store()
        var kept: KaitRunScope<Unit>? = null
        store.withRunLease("kept") {
            agent.runScope(store, "kept", Unit) {
                durableStep<String>("first", 1, boundTo = "first") { "done" }
                kept = this
            }
        }
        val refused = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("kept") { kept!!.durableStep<String>("second", 1, boundTo = "second") { "borrowed" } }
        }
        assertEquals(ExecutionConflictReason.StaleVersion, refused.reason)
        assertNull(store.loadRun("kept")!!.stepRecord(StepKey("second", 1)))
    }

    @Test
    fun `a leased run's steps complete and replay inside later leases`() = runBlocking {
        val store = store()
        val first = store.withRunLease("ok") {
            agent.runScope(store, "ok", Unit) {
                durableStep<String>("pay", 1, boundTo = "pay") { calls.incrementAndGet(); "paid" } +
                    tools.call(ping, 0, 0).text
            }
        }
        val replay = store.withRunLease("ok") {
            agent.runScope(store, "ok", Unit) { durableStep<String>("pay", 1, boundTo = "pay") { error("must not run again") } }
        }
        assertEquals("paidpong", first)
        assertEquals("paid", replay)
        assertEquals(2, calls.get())
        assertEquals(2L, store.leaseState("ok")!!.first)
        withTimeoutCheck { store.withRunLease("ok") { } }
    }

    @Test
    fun `the documented run lease runs its step once`() = runBlocking {
        val store = store()
        // region run-lease
        val booked = store.withRunLease("booking-42") {
            agent.runScope(store, "booking-42", Unit) {
                durableStep<String>("book-room", 1, boundTo = "room-7") { "booked room-7" }
            }
        }
        // endregion
        assertEquals("booked room-7", booked)
        assertEquals(1L, store.leaseState("booking-42")!!.first)
    }

    private suspend fun withTimeoutCheck(block: suspend () -> Unit) = kotlinx.coroutines.withTimeout(5.seconds) { block() }

    @Test
    fun `a step whose lease ended while its start was recorded does not enter its block`(): Unit = runBlocking {
        val store = store()
        val slowStart = object : RunLeases by store {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                store.startStep(runId, step, intent, expectedVersion).also { store.endLease(runId) }
        }
        assertFailsWith<ExecutionConflictException> {
            slowStart.withRunLease("late") {
                agent.runScope(slowStart, "late", Unit) {
                    durableStep<String>("charge", 1, boundTo = "charge") { calls.incrementAndGet(); "charged" }
                }
            }
        }
        assertEquals(0, calls.get(), "the block was entered under a lease that had ended")
    }
}
