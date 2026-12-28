package dev.ryvn.kait.leases

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * What every [RunLeases] store of this repository must do, on real time with short leases. Each store's test extends
 * it and gives the internal seams the cases need: a store with shortened lease timing, the lease number and nonce of
 * a run, and a way to end a lease on the store's side as a paused worker would see it.
 */
@OptIn(ExperimentalKaitApi::class)
abstract class RunLeasesContract {
    /**
     * A store over new, empty storage whose leases last [ttlMillis], renew every [renewMillis] and stop work after
     * [watchdogMillis] without renewal, which the worker measures on [workerTime].
     */
    protected abstract fun leasedStore(
        ttlMillis: Long,
        renewMillis: Long,
        watchdogMillis: Long,
        workerTime: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ): RunLeases

    /** Another store over the storage of the last [leasedStore], as a second worker would open, with the same timing. */
    protected abstract fun secondStore(): RunLeases

    /** The number of the last lease of [runId], or null when the run has no lease row. */
    protected abstract fun leaseEpoch(runId: String): Long?

    /** The nonce of the live lease of [runId], or null. */
    protected abstract fun leaseNonce(runId: String): String?

    /** When the lease of [runId] ends on the store's time, in epoch milliseconds. */
    protected abstract fun leaseEnd(runId: String): Long

    /** Ends the lease of [runId] on the store's side, as if its worker had been paused past its end. */
    protected abstract fun expireLease(runId: String)

    protected open fun dispose() {}

    @AfterEach
    fun disposeStores() = dispose()

    private val state = JsonObject(emptyMap())

    private fun intent(id: String) = buildJsonObject { put("step", id) }

    private fun result(value: String) = buildJsonObject { put("v", 1); put("result", value) }

    private val charge = StepKey("charge", 1)

    private suspend fun conflict(block: suspend () -> Unit): ExecutionConflictException {
        try {
            block()
        } catch (e: ExecutionConflictException) {
            return e
        }
        fail<Unit>("expected KAIT-E126")
        error("unreachable")
    }

    private fun ExecutionConflictException.leaseRefusal() {
        assertEquals(ExecutionConflictReason.StaleVersion, reason, message)
        assertNull(expectedVersion)
    }

    @Test
    fun `one worker holds a run, a second is refused, and the next lease is numbered one higher`() = runBlocking {
        val first = leasedStore(ttlMillis = 2_000, renewMillis = 500, watchdogMillis = 1_900)
        val second = secondStore()
        val inside = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val bodies = AtomicInteger()
        val holder = async(Dispatchers.Default) {
            first.withRunLease("race") {
                bodies.incrementAndGet()
                first.saveRun("race", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                inside.complete(Unit)
                leave.await()
            }
        }
        inside.await()
        val before = leaseEnd("race")
        val refused = conflict { second.withRunLease("race") { bodies.incrementAndGet() } }
        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertNull(refused.step)
        val until = refused.leaseUntil!!
        assertTrue(until.toEpochMilli() in before..leaseEnd("race"), "the end of the lease, which a renewal may have moved meanwhile")
        assertTrue(until.toString() in refused.message!!, refused.message)
        assertEquals(1L, leaseEpoch("race"))
        leave.complete(Unit)
        holder.await()
        second.withRunLease("race") { bodies.incrementAndGet() }
        assertEquals(2, bodies.get())
        assertEquals(2L, leaseEpoch("race"))
    }

    /** Waits until the end of [runId]'s lease moved three times: the worker then counts a renewal that it began after this call. */
    private suspend fun awaitRenewals(runId: String) = withTimeout(25_000) {
        repeat(3) {
            val end = leaseEnd(runId)
            while (leaseEnd(runId) <= end) delay(20)
        }
    }

    @Test
    fun `renewals keep the lease and change no version`() = runBlocking {
        val workerTime = TestTimeSource()
        val store = leasedStore(ttlMillis = 30_000, renewMillis = 1_000, watchdogMillis = 29_000, workerTime)
        val version = store.withRunLease("beat") {
            val v = store.saveRun("beat", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            workerTime += 20.seconds
            awaitRenewals("beat")
            workerTime += 20.seconds
            store.checkRunLease("beat")
            val competitor = CoroutineScope(Dispatchers.Default).async { conflict { secondStore().withRunLease("beat") { } } }
            assertEquals(ExecutionConflictReason.StepRunning, competitor.await().reason)
            assertEquals(v, store.loadRun("beat")!!.run.version)
            store.saveRun("beat", RunStatus.Running, state, v)
        }
        assertEquals(version, store.loadRun("beat")!!.run.version)
        assertEquals(1L, leaseEpoch("beat"))
    }

    @Test
    fun `a paused worker that lost its lease records nothing, not even an identical outcome, and its release keeps the successor's`() = runBlocking {
        val store = leasedStore(ttlMillis = 30_000, renewMillis = 60_000, watchdogMillis = 60_000)
        val successor = secondStore()
        var v = 0L
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val successorIn = CompletableDeferred<Unit>()
        val successorOut = CompletableDeferred<Unit>()
        val paused = async(Dispatchers.Default) {
            store.withRunLease("stale") {
                v = store.saveRun("stale", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                v = store.startStep("stale", StepKey("a", 1), intent("a"), v)
                v = store.completeStep("stale", StepKey("a", 1), result("one"), v)
                started.complete(Unit)
                resume.await()
                listOf(
                    conflict { store.checkRunLease("stale") },
                    conflict { store.completeStep("stale", StepKey("a", 1), result("one"), v) },
                    conflict { store.failStep("stale", StepKey("a", 1), result("x"), v) },
                    conflict { store.startStep("stale", StepKey("b", 1), intent("b"), v) },
                    conflict { store.saveRun("stale", RunStatus.Finished, state, v) },
                )
            }
        }
        started.await()
        expireLease("stale")
        val successorWork = async(Dispatchers.Default) {
            successor.withRunLease("stale") {
                successorIn.complete(Unit)
                successorOut.await()
                successor.checkRunLease("stale")
                successor.saveRun("stale", RunStatus.Running, state, successor.loadRun("stale")!!.run.version)
            }
        }
        successorIn.await()
        val nonce = leaseNonce("stale")
        resume.complete(Unit)
        val refusals = paused.await()
        refusals.forEach { it.leaseRefusal() }
        assertNotNull(nonce)
        refusals.forEach { assertFalse(it.message!!.contains(nonce!!), "a refusal names the nonce") }
        assertEquals(nonce, leaseNonce("stale"), "the paused worker's release cleared the successor's lease")
        successorOut.complete(Unit)
        val after = successorWork.await()
        assertEquals(after, store.loadRun("stale")!!.run.version)
        assertEquals(2L, leaseEpoch("stale"))
    }

    @Test
    fun `a refused renewal cancels the work and the caller gets KAIT-E126 with the renewal failure suppressed`() = runBlocking {
        val store = leasedStore(ttlMillis = 2_000, renewMillis = 100, watchdogMillis = 1_900)
        val cancelled = CompletableDeferred<Boolean>()
        val failure = conflict {
            store.withRunLease("lost") {
                store.saveRun("lost", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                expireLease("lost")
                try {
                    withTimeout(5_000) { awaitCancellation() }
                } catch (e: CancellationException) {
                    cancelled.complete(e !is kotlinx.coroutines.TimeoutCancellationException)
                    throw e
                }
            }
        }
        failure.leaseRefusal()
        assertTrue(cancelled.await())
        assertTrue(failure.suppressed.any { it is ExecutionConflictException })
    }

    @Test
    fun `work is cancelled when no renewal succeeds before the watchdog`() = runBlocking {
        val store = leasedStore(ttlMillis = 2_000, renewMillis = 60_000, watchdogMillis = 300)
        val failure = conflict {
            store.withRunLease("watchdog") {
                store.saveRun("watchdog", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                withTimeout(5_000) { awaitCancellation() }
            }
        }
        failure.leaseRefusal()
        assertTrue(failure.suppressed.isNotEmpty())
    }

    @Test
    fun `a cancelled caller gets its cancellation and the lease is given up at once`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val inside = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            store.withRunLease("cancel") {
                store.saveRun("cancel", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                inside.complete(Unit)
                awaitCancellation()
            }
        }
        inside.await()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(leaseNonce("cancel"))
        secondStore().withRunLease("cancel") { }
        assertEquals(2L, leaseEpoch("cancel"))
    }

    @Test
    fun `changes to a leased run from outside a lease are refused, approval decisions are not`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val binding = ApprovalBinding("bypass", StepKey("pay", 1), "pay", "sha256:00", "alice", "acme", "v1")
        val v = store.withRunLease("bypass") {
            val created = store.saveRun("bypass", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.requestApproval("bypass", "ap-1", binding, Instant.now().plusSeconds(3_600), created)
        }
        conflict { store.saveRun("bypass", RunStatus.Running, state, v) }.leaseRefusal()
        conflict { store.startStep("bypass", StepKey("s", 1), intent("s"), v) }.leaseRefusal()
        conflict { store.requestApproval("bypass", "ap-2", binding, Instant.now().plusSeconds(3_600), v) }.leaseRefusal()
        conflict { store.checkRunLease("bypass") }.leaseRefusal()
        assertEquals(ApprovalState.Approved, store.decideApproval("bypass", "ap-1", true, "bob")!!.state)
        assertEquals(v, store.loadRun("bypass")!!.run.version)
    }

    @Test
    fun `a run created outside any lease keeps its behaviour and cannot be leased`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        var v = store.saveRun("plain", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.checkRunLease("plain")
        v = store.startStep("plain", StepKey("a", 1), intent("a"), v)
        conflict { store.withRunLease("plain") { fail<Unit>("a plain run was leased") } }.leaseRefusal()
        v = store.completeStep("plain", StepKey("a", 1), result("ok"), v)
        assertEquals(v, store.loadRun("plain")!!.run.version)
        store.checkRunLease("never-saved")
    }

    @Test
    fun `a finished run is never leased again`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        store.withRunLease("done") {
            val v = store.saveRun("done", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.saveRun("done", RunStatus.Finished, state, v)
        }
        assertEquals(ExecutionConflictReason.RunFinished, conflict { store.withRunLease("done") { } }.reason)
    }

    @Test
    fun `a reserved id is created only inside its lease and an empty reservation can be taken over`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        store.withRunLease("reserved") { }
        conflict { store.saveRun("reserved", RunStatus.Running, state, RunSnapshot.NO_VERSION) }.leaseRefusal()
        assertNull(store.loadRun("reserved"))
        store.withRunLease("reserved") { store.saveRun("reserved", RunStatus.Running, state, RunSnapshot.NO_VERSION) }
        assertEquals(2L, leaseEpoch("reserved"))
    }

    @Test
    fun `a coroutine that escaped the lease cannot use it after the lease ended`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val go = CompletableDeferred<Unit>()
        var escaped: kotlinx.coroutines.Deferred<ExecutionConflictException>? = null
        store.withRunLease("escape") {
            val v = store.saveRun("escape", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            escaped = CoroutineScope(currentCoroutineContext().minusKey(Job) + Dispatchers.Default).async {
                go.await()
                conflict { store.startStep("escape", StepKey("late", 1), intent("late"), v) }
            }
        }
        go.complete(Unit)
        escaped!!.await().leaseRefusal()
        assertNull(store.loadRun("escape")!!.steps.firstOrNull { it.step == StepKey("late", 1) })
    }

    @Test
    fun `a nested lease of the same run reuses it and of another run stacks`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        store.withRunLease("outer") {
            store.saveRun("outer", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.withRunLease("outer") { store.checkRunLease("outer") }
            store.withRunLease("inner") {
                store.saveRun("inner", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                store.checkRunLease("outer")
                store.checkRunLease("inner")
            }
            conflict { store.saveRun("inner", RunStatus.Finished, state, store.loadRun("inner")!!.run.version) }.leaseRefusal()
        }
        assertEquals(1L, leaseEpoch("outer"))
        assertEquals(1L, leaseEpoch("inner"))
    }

    @Test
    fun `a later lease reconciles a step an earlier lease left started, once`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val step = StepKey("charge", 1)
        store.withRunLease("recover") {
            val v = store.saveRun("recover", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.startStep("recover", step, intent("charge"), v)
        }
        val recorded = store.withRunLease("recover") {
            val stored = store.loadRun("recover")!!
            assertTrue(stored.steps.single() is StepRecord.Started)
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict { store.startStep("recover", step, intent("charge"), stored.run.version) }.reason)
            val v = store.completeStep("recover", step, result("confirmed"), stored.run.version)
            assertEquals(v, store.completeStep("recover", step, result("confirmed"), stored.run.version))
            v
        }
        assertEquals(recorded, store.loadRun("recover")!!.run.version)
    }

    /** Leaves step [charge] of a new run [runId] started by a worker that is gone; the call it made may land until [leaseUntil]. */
    private suspend fun leaveWriteStarted(store: RunLeases, runId: String, leaseUntil: Instant) = store.withRunLease(runId) {
        val v = store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep(runId, charge, buildJsonObject { put("owner", "worker-a"); put("leaseUntil", leaseUntil.toString()) }, v)
    }

    private suspend fun version(store: RunLeases, runId: String): Long = store.loadRun(runId)!!.run.version

    @Test
    fun `a later lease records a step as completed at once, and as failed only once the lease in its intent ended`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val end = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.MILLIS)
        for (run in listOf("landed", "unknown")) leaveWriteStarted(store, run, end)
        leaveWriteStarted(store, "over", Instant.now().minusSeconds(3_600))

        store.withRunLease("landed") { store.completeStep("landed", charge, result("receipt 9"), version(store, "landed")) }
        assertEquals(result("receipt 9"), (store.loadRun("landed")!!.steps.single() as StepRecord.Completed).result)

        val before = version(store, "unknown")
        val refused = store.withRunLease("unknown") { conflict { store.failStep("unknown", charge, result("x"), before) } }
        assertEquals(listOf(ExecutionConflictReason.StepRunning, charge, end), listOf(refused.reason, refused.step, refused.leaseUntil))
        for (said in listOf("$end", "reconcileCompleted", "reconcileFailed")) assertTrue(said in refused.message!!, refused.message)
        assertTrue(store.loadRun("unknown")!!.steps.single() is StepRecord.Started)
        assertEquals(before, version(store, "unknown"))

        store.withRunLease("over") { store.failStep("over", charge, result("never sent"), version(store, "over")) }
        assertTrue(store.loadRun("over")!!.steps.single() is StepRecord.Failed)
    }

    @Test
    fun `a worker that comes back to a step another recorded as completed records nothing more`() = runBlocking {
        val store = leasedStore(ttlMillis = 30_000, renewMillis = 60_000, watchdogMillis = 60_000)
        val second = secondStore()
        val sent = CompletableDeferred<Long>()
        val back = CompletableDeferred<Unit>()
        val worker = async(Dispatchers.Default) {
            store.withRunLease("late") {
                val v = store.saveRun("late", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                val started = store.startStep("late", charge, buildJsonObject { put("leaseUntil", Instant.now().plusSeconds(3_600).toString()) }, v)
                sent.complete(started)
                back.await()
                listOf<suspend () -> Unit>(
                    { store.completeStep("late", charge, result("its own answer"), started) },
                    { store.completeStep("late", charge, result("receipt 9"), started) },
                    { store.failStep("late", charge, result("timed out"), started) },
                ).map { conflict(it) }
            }
        }
        val started = sent.await()
        expireLease("late")
        val settled = second.withRunLease("late") { second.completeStep("late", charge, result("receipt 9"), started) }
        back.complete(Unit)

        worker.await().forEach { it.leaseRefusal() }
        val stored = second.loadRun("late")!!
        assertEquals(settled, stored.run.version)
        assertEquals(result("receipt 9"), (stored.steps.single() as StepRecord.Completed).result)
        val events = (second as RunRecords).runRecord("late").getValue("events").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }
        assertEquals(listOf("step.started", "step.completed"), events.filter { it.startsWith("step.") })
    }

    @Test
    fun `of two that record a step at once one wins, and the other reads what it recorded`() = runBlocking {
        val stores = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000).let { mapOf("a" to it, "b" to secondStore()) }
        val first = stores.getValue("a")
        for (round in 1..3) {
            val run = "both-$round"
            leaveWriteStarted(first, run, Instant.now().plusSeconds(3_600))
            val ends = stores.map { (name, store) ->
                async(Dispatchers.Default) {
                    name to runCatching { store.withRunLease(run) { store.completeStep(run, charge, result(name), version(store, run)) } }.exceptionOrNull()
                }
            }.awaitAll()

            val winner = ends.single { it.second == null }.first
            val (loser, refused) = ends.single { it.second != null }
            assertTrue(
                (refused as ExecutionConflictException).reason in setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepCompleted),
                "$refused",
            )
            val store = stores.getValue(loser)
            assertEquals(result(winner), (store.loadRun(run)!!.steps.single() as StepRecord.Completed).result)
            val again = store.withRunLease(run) { conflict { store.completeStep(run, charge, result(loser), version(store, run)) } }
            assertEquals(ExecutionConflictReason.StepCompleted, again.reason)
        }
    }

    /** Runs [work] as an application does whose turn has one thread to run on, on a thread of this test. */
    private val callersWithOneThread = mapOf<String, (suspend () -> Unit) -> Unit>(
        "runBlocking" to { work -> runBlocking { work() } },
        "own-dispatcher" to { work -> Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { runBlocking(it) { work() } } },
        "unconfined" to { work -> runBlocking(Dispatchers.Unconfined) { work() } },
    )

    @Test
    fun `work that blocks its caller's only thread for longer than the lease keeps the lease`() {
        val store = leasedStore(ttlMillis = 3_000, renewMillis = 300, watchdogMillis = 2_900)
        val second = secondStore()
        val threads = Executors.newCachedThreadPool()
        try {
            val callers = callersWithOneThread.map { (run, caller) ->
                run to threads.submit {
                    caller {
                        store.withRunLease(run) {
                            val v = store.saveRun(run, RunStatus.Running, state, RunSnapshot.NO_VERSION)
                            Thread.sleep(4_500)
                            store.saveRun(run, RunStatus.Running, state, v)
                        }
                    }
                }
            }
            Thread.sleep(3_800)
            for (run in callersWithOneThread.keys) {
                val refused = runBlocking { conflict { second.withRunLease(run) { } } }
                assertEquals(ExecutionConflictReason.StepRunning, refused.reason, run)
            }
            for ((run, caller) in callers) {
                caller.get()
                assertEquals(1L, leaseEpoch(run), run)
            }
        } finally {
            threads.shutdownNow()
        }
    }

    @Test
    fun `a lease is renewed while other work blocks every thread of the shared dispatchers`() = runBlocking {
        val store = leasedStore(ttlMillis = 3_000, renewMillis = 300, watchdogMillis = 2_900)
        store.withRunLease("crowded") {
            val v = store.saveRun("crowded", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            val blocked = AtomicInteger()
            val others = listOf(Dispatchers.Default to Runtime.getRuntime().availableProcessors().coerceAtLeast(2), Dispatchers.IO to 64)
                .flatMap { (dispatcher, threads) -> List(threads) { launch(dispatcher) { blocked.incrementAndGet(); Thread.sleep(4_500) } } }
            delay(3_800)
            assertEquals(others.size, blocked.get(), "every thread is taken")
            others.joinAll()
            store.saveRun("crowded", RunStatus.Running, state, v)
        }
        assertEquals(1L, leaseEpoch("crowded"))
    }

    @Test
    fun `an empty run id is refused before anything is leased`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        try {
            store.withRunLease("") { }
            fail<Unit>("an empty run id was leased")
        } catch (_: IllegalArgumentException) {
        }
        Unit
    }

    @Test
    fun `no refusal message names a lease nonce`() = runBlocking {
        val store = leasedStore(ttlMillis = 60_000, renewMillis = 10_000, watchdogMillis = 59_000)
        val inside = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) {
            store.withRunLease("quiet") {
                store.saveRun("quiet", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                inside.complete(Unit)
                leave.await()
            }
        }
        inside.await()
        val nonce = leaseNonce("quiet")!!
        val messages = listOf(
            conflict { secondStore().withRunLease("quiet") { } },
            conflict { store.saveRun("quiet", RunStatus.Running, state, 1) },
            conflict { store.checkRunLease("quiet") },
        ).map { it.message!! + it.suppressed.joinToString { s -> s.message.orEmpty() } }
        leave.complete(Unit)
        holder.await()
        messages.forEach { assertFalse(nonce in it, it) }
        assertFalse(JsonPrimitive(nonce).content in store.loadRun("quiet").toString())
    }
}
