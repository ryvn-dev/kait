@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.leases.RunLeasesContract
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class InMemoryRunLeasesTest : RunLeasesContract() {
    private var store = InMemoryExecutionStore()

    override fun leasedStore(
        ttlMillis: Long,
        renewMillis: Long,
        watchdogMillis: Long,
        workerTime: TimeSource.WithComparableMarks,
    ): RunLeases {
        store = InMemoryExecutionStore(maxRuns = 3)
        store.leaseTiming = LeaseTiming(ttlMillis, renewMillis.milliseconds, watchdogMillis.milliseconds, timeSource = workerTime)
        return store
    }

    override fun secondStore(): RunLeases = store

    override fun leaseEpoch(runId: String): Long? = store.leaseState(runId)?.first

    override fun leaseNonce(runId: String): String? = store.leaseState(runId)?.second

    override fun leaseEnd(runId: String): Long {
        val row = (InMemoryExecutionStore::class.java.getDeclaredField("leases").apply { isAccessible = true }.get(store) as Map<*, *>)[runId]!!
        return row.javaClass.getDeclaredField("untilMs").apply { isAccessible = true }.getLong(row)
    }

    override fun expireLease(runId: String) = store.endLease(runId)

    @Test
    fun `a random source slower than the lease takes no time of the lease`() = runBlocking {
        val store = leasedStore(2_000, 500, 1_900) as InMemoryExecutionStore
        val time = TestTimeSource()
        store.leaseTiming = LeaseTiming(2_000, 500.milliseconds, 1_900.milliseconds, timeSource = time) {
            time += 8.seconds
            UUID.randomUUID().toString()
        }
        store.withRunLease("seeded") {
            store.checkRunLease("seeded")
            store.saveRun("seeded", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        }
        assertEquals(RunStatus.Running, store.loadRun("seeded")?.run?.status)
    }

    @Test
    fun `under runTest a lease waits for no real thread, so no time is skipped`() = runTest {
        var skipped = false
        val later = launch { delay(1.hours); skipped = true }
        repeat(500) { store.withRunLease("quick-$it") { yield() } }
        assertFalse(skipped, "an hour passed while a lease was given up")
        assertEquals(0, currentTime)
        later.cancel()
    }

    @Test
    fun `a full store refuses a new lease, and an evicted leased run is never created or leased again`() = runBlocking {
        val store = leasedStore(60_000, 10_000, 59_000) as InMemoryExecutionStore
        val state = JsonObject(emptyMap())
        store.withRunLease("gone") {
            val v = store.saveRun("gone", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.saveRun("gone", RunStatus.Finished, state, v)
        }
        repeat(3) { store.saveRun("open-$it", RunStatus.Running, state, RunSnapshot.NO_VERSION) }
        assertEquals(null, store.loadRun("gone"))
        assertFailsWith<IllegalStateException> { store.withRunLease("new") { } }
        assertEquals(ExecutionConflictReason.RunNotFound, assertFailsWith<ExecutionConflictException> { store.withRunLease("gone") { } }.reason)
        assertEquals(
            ExecutionConflictReason.StaleVersion,
            assertFailsWith<ExecutionConflictException> { store.saveRun("gone", RunStatus.Running, state, RunSnapshot.NO_VERSION) }.reason,
        )
    }

    @Test
    fun `a refused renewal stops the block without waiting for the watchdog`(): Unit = runBlocking {
        val store = leasedStore(60_000, 100, 59_000) as InMemoryExecutionStore
        var finished = false
        assertFailsWith<ExecutionConflictException> {
            store.withRunLease("lost") {
                store.saveRun("lost", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
                store.endLease("lost")
                delay(5.seconds)
                finished = true
            }
        }
        assertFalse(finished, "the block ran on for 5 s after its renewal was refused")
    }

    private suspend fun underLease(renew: suspend (LeaseGrant) -> Unit, block: suspend () -> Unit) = runUnderLease(
        Any(), "run", LeaseTiming(renewEvery = 20.milliseconds), { runId, nonce -> LeaseGrant(runId, 1, nonce) }, renew, { }, block,
    )

    @Test
    fun `a renewal refused after an earlier one failed is what the caller gets, with the failure under it`() = runBlocking {
        val failure = IOException("the store did not answer")
        val renewals = AtomicInteger()
        val lost = assertFailsWith<ExecutionConflictException> {
            underLease({ throw if (renewals.incrementAndGet() == 1) failure else noLiveLease("run") }) { awaitCancellation() }
        }
        val refused = assertIs<ExecutionConflictException>(lost.suppressed.single())
        assertEquals(listOf<Throwable>(failure), refused.suppressed.toList())
    }

    @Test
    fun `a renewal that failed before one succeeded is no lost lease when the block ends on its own time limit`() = runBlocking {
        val renewals = AtomicInteger()
        val renewed = CompletableDeferred<Unit>()
        val ended = runCatching {
            underLease({
                when (renewals.incrementAndGet()) {
                    1 -> throw IOException("the store did not answer")
                    3 -> renewed.complete(Unit)
                }
            }) {
                renewed.await()
                withTimeout(1.milliseconds) { awaitCancellation() }
            }
        }.exceptionOrNull()
        assertIs<TimeoutCancellationException>(ended)
        assertEquals(emptyList<Throwable>(), ended.suppressed.toList())
    }
}
