@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.leases.RunLeasesContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

class InMemoryRunLeasesTest : RunLeasesContract() {
    private var store = InMemoryExecutionStore()

    override fun leasedStore(ttlMillis: Long, renewMillis: Long, watchdogMillis: Long): RunLeases {
        store = InMemoryExecutionStore(maxRuns = 3)
        store.leaseTiming = LeaseTiming(ttlMillis, renewMillis.milliseconds, watchdogMillis.milliseconds)
        return store
    }

    override fun secondStore(): RunLeases = store

    override fun leaseEpoch(runId: String): Long? = store.leaseState(runId)?.first

    override fun leaseNonce(runId: String): String? = store.leaseState(runId)?.second

    override fun expireLease(runId: String) = store.endLease(runId)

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
}
