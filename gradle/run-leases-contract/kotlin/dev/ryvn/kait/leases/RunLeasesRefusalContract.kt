package dev.ryvn.kait.leases

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a worker without the live lease of a run cannot do to it on any [RunLeases] store: change the run, or use, extend
 * or end the lease that another worker holds. Each store's test gives the stores of its [RunLeasesContract].
 */
@OptIn(ExperimentalKaitApi::class)
abstract class RunLeasesRefusalContract(stores: LeasedStores) : RunLeasesSetup(), LeasedStores by stores {
    private val open = StepKey("open", 1)

    private fun binding(runId: String) = ApprovalBinding(runId, StepKey("pay", 1), "pay", "sha256:00", "alice", "acme", "v1")

    /** Saves run [runId] under a lease of [store], with a step that ended, one left started and an approval nobody decided. */
    private suspend fun enrolled(store: RunLeases, runId: String): Long = store.withRunLease(runId) {
        var v = store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
        v = store.startStep(runId, charge, intent("charge"), v)
        v = store.completeStep(runId, charge, result("receipt 9"), v)
        v = store.startStep(runId, open, intent("open"), v)
        store.requestApproval(runId, "ap-1", binding(runId), Instant.now().plusSeconds(3_600), v)
    }

    /** Every change of run [runId] at version [v] that needs its lease, each of which would change what is stored. */
    private fun changes(store: RunLeases, runId: String, v: Long): List<suspend () -> Unit> = listOf(
        { store.saveRun(runId, RunStatus.Finished, intent("other state"), v) },
        { store.startStep(runId, StepKey("late", 1), intent("late"), v) },
        { store.completeStep(runId, open, result("late"), v) },
        { store.failStep(runId, open, result("late"), v) },
        { store.requestApproval(runId, "ap-2", binding(runId), Instant.now().plusSeconds(3_600), v) },
    )

    @Test
    fun `a change without the live lease of the run leaves its state, steps, approvals and version as they were`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val v = enrolled(store, "whole")
        val before = store.loadRun("whole")!!
        assertEquals(2 to 1, before.steps.size to before.approvals.size)
        suspend fun refuseAll() = changes(store, "whole", v).forEach { change ->
            conflict { change() }.leaseRefusal()
            assertEquals(before, store.loadRun("whole"))
        }

        refuseAll()
        val held = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) {
            secondStore().withRunLease("whole") { held.complete(Unit); leave.await() }
        }
        held.await()
        refuseAll()
        leave.complete(Unit)
        holder.await()

        store.withRunLease("whole") { changes(store, "whole", v).first()() }
        assertEquals(RunStatus.Finished, store.loadRun("whole")!!.run.status)
    }

    @Test
    fun `a former owner's renewal after a takeover ends its work and changes nothing of the successor's lease`() = runBlocking {
        val store = leasedStore(ttlMillis = 30_000, renewMillis = 1_500, watchdogMillis = 29_000)
        val runs = listOf("held", "given up")
        val inside = runs.associateWith { CompletableDeferred<Unit>() }
        val cut = runs.associateWith { AtomicBoolean() }
        val formers = runs.associateWith { run ->
            async(Dispatchers.Default) {
                conflict {
                    store.withRunLease(run) {
                        store.saveRun(run, RunStatus.Running, state, RunSnapshot.NO_VERSION)
                        inside.getValue(run).complete(Unit)
                        try {
                            withTimeout(20_000) { awaitCancellation() }
                        } finally {
                            cut.getValue(run).set(true)
                        }
                    }
                }
            }
        }
        inside.values.forEach { it.await() }
        runs.forEach(::expireLease)
        val successor = secondStore()
        successor.withRunLease("given up") { }
        val givenUp = leaseEnd("given up")
        successor.withRunLease("held") {
            val nonce = leaseNonce("held")
            assertNotNull(nonce)
            assertTrue(cut.values.none { it.get() }, "a renewal was refused before the takeover")

            for (former in formers.values) {
                val failure = former.await()
                failure.leaseRefusal()
                assertTrue(failure.suppressed.any { it is ExecutionConflictException }, "no renewal was refused")
            }

            assertTrue(cut.values.all { it.get() })
            assertEquals(listOf(nonce, null), runs.map(::leaseNonce))
            assertEquals(listOf(2L, 2L), runs.map(::leaseEpoch))
            assertEquals(givenUp, leaseEnd("given up"))
            successor.checkRunLease("held")
            successor.saveRun("held", RunStatus.Finished, state, successor.loadRun("held")!!.run.version)
        }
        assertEquals(RunStatus.Finished, store.loadRun("held")!!.run.status)
    }

    @Test
    fun `a coroutine that escaped its lease cannot use, renew or join the lease of a successor`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val successor = secondStore()
        val goOn = CompletableDeferred<Unit>()
        val joined = AtomicBoolean()
        var v = 0L
        val escaped: Deferred<List<ExecutionConflictException>> = store.withRunLease("escape") {
            v = store.saveRun("escape", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            v = store.startStep("escape", open, intent("open"), v)
            CoroutineScope(currentCoroutineContext().minusKey(Job) + Dispatchers.Default).async {
                goOn.await()
                val uses = listOf(store, successor).flatMap { through ->
                    changes(through, "escape", v) + suspend { through.checkRunLease("escape") }
                }
                (uses + suspend { store.withRunLease("escape") { joined.set(true) } }).map { conflict(it) }
            }
        }

        successor.withRunLease("escape") {
            val before = successor.loadRun("escape")!!
            val lease = listOf(leaseNonce("escape"), leaseEpoch("escape"), leaseEnd("escape"))
            assertNotNull(lease.first())
            goOn.complete(Unit)
            escaped.await().forEach { it.leaseRefusal() }

            assertFalse(joined.get())
            assertEquals(lease, listOf(leaseNonce("escape"), leaseEpoch("escape"), leaseEnd("escape")))
            assertEquals(before, successor.loadRun("escape"))
            successor.completeStep("escape", open, result("confirmed"), v)
        }
        assertTrue(store.loadRun("escape")!!.steps.single() is StepRecord.Completed)
        assertNull(leaseNonce("escape"))
    }
}
