@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.finishExpiredTurns
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class ExpiredTurnSweepTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private fun agent(script: TurnScript, on: ExecutionStore = store) = desk.agent(script.model(), on)

    private suspend fun paused(runId: String, script: TurnScript = TurnScript(calls(book("c1")))): PendingApproval =
        assertIs<Turn.AwaitingApproval>(agent(script).start("Book", context = alice, runId = runId, owner = aliceOwner))
            .approvals.single()

    private suspend fun finishedReason(block: suspend () -> Unit): ExecutionConflictReason =
        assertFailsWith<ExecutionConflictException> { block() }.reason

    @Test
    fun `a waiting turn whose approvals expired past the grace is finished once, and every later call finds it finished`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused("r1", script)
        clock.set(at("10:40"))

        val swept = store.finishExpiredTurns(grace = 5.minutes)
        val again = store.finishExpiredTurns(grace = 5.minutes)

        assertEquals(listOf("r1"), swept)
        assertEquals(emptyList(), again)
        val run = store.loadRun("r1")!!
        assertEquals(RunStatus.Finished, run.run.status)
        assertFalse("messages" in (run.run.state as JsonObject), run.run.state.toString())
        assertEquals(emptyList(), store.listApprovals(limit = 10))
        assertEquals(ApprovalState.Expired, store.loadApproval("r1", pending.approvalId)!!.state)
        assertEquals(ExecutionConflictReason.RunFinished, finishedReason { agent(script).resume("r1", alice, aliceOwner) })
        assertEquals(ExecutionConflictReason.RunFinished, finishedReason { agent(script).pendingApprovals("r1", aliceOwner) })
        assertEquals(
            ExecutionConflictReason.RunFinished,
            finishedReason { agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob")) },
        )
        assertEquals(
            ExecutionConflictReason.RunFinished,
            finishedReason { store.decideApproval("r1", pending.approvalId, approved = true, decidedBy = "manager-bob") },
        )
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a turn within the grace or with a live approval is left, and the live one is still decided and used once`(): Unit = runBlocking {
        paused("early")
        clock.set(at("10:20"))
        val live = paused("late")

        clock.set(at("10:33"))
        val withinGrace = store.finishExpiredTurns(grace = 5.minutes)
        clock.set(at("10:40"))
        val pastGrace = store.finishExpiredTurns(grace = 5.minutes)
        val done = agent(TurnScript()).resume("late", alice, aliceOwner, ApprovalDecision.approve(live.approvalId, by = "manager-bob"))

        assertEquals(emptyList(), withinGrace)
        assertEquals(listOf("early"), pastGrace)
        assertIs<Turn.Completed>(done)
        assertEquals(listOf("book hotel-1"), desk.ops)
        assertEquals(RunStatus.Finished, store.loadRun("late")!!.run.status)
        assertEquals(emptyList(), store.finishExpiredTurns(grace = Duration.ZERO))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `an approved turn nobody resumed is finished once its approval expired past the grace, and its write never runs`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused("r1", script)
        agent(script).decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        clock.set(at("10:31"))

        assertEquals(emptyList(), store.finishExpiredTurns(grace = 5.minutes))
        clock.set(at("10:36"))
        assertEquals(listOf("r1"), store.finishExpiredTurns(grace = 5.minutes))
        assertEquals(ExecutionConflictReason.RunFinished, finishedReason { agent(script).resume("r1", alice, aliceOwner) })
        assertEquals(ApprovalState.Approved, store.loadApproval("r1", pending.approvalId)!!.state)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a running turn, a turn with a call started, and a run that is not a turn are never finished`(): Unit = runBlocking {
        paused("running")
        val loaded = store.loadRun("running")!!.run
        store.withRunLease("running") { store.saveRun("running", RunStatus.Running, loaded.state, loaded.version) }
        paused("started")
        store.withRunLease("started") {
            store.startStep("started", StepKey("reconcile-me", 1), JsonObject(emptyMap()), store.loadRun("started")!!.run.version)
        }
        val plain = store.saveRun("plain", RunStatus.Waiting, buildJsonObject { put("label", "my run") }, RunSnapshot.NO_VERSION)
        store.requestApproval(
            "plain", "ap-1", ApprovalBinding("plain", StepKey("pay", 1), "pay", "h", "alice", "acme", "v1"), at("10:05"), plain,
        )
        clock.set(at("12:00"))

        assertEquals(emptyList(), store.finishExpiredTurns(grace = Duration.ZERO))
        assertEquals(
            listOf(RunStatus.Running, RunStatus.Waiting, RunStatus.Waiting),
            listOf("running", "started", "plain").map { store.loadRun(it)!!.run.status },
        )
    }

    @Test
    fun `a turn a resume moved after the sweep read it is left for the next call`(): Unit = runBlocking {
        paused("r1")
        clock.set(at("10:40"))
        var moved = false
        val racing = object : RunLeases by store {
            override suspend fun loadRun(runId: String): StoredRun? {
                val read = store.loadRun(runId) ?: return null
                if (!moved) {
                    moved = true
                    store.withRunLease(runId) { store.saveRun(runId, read.run.status, read.run.state, read.run.version) }
                }
                return read
            }
        }

        assertEquals(emptyList(), racing.finishExpiredTurns(grace = 5.minutes))
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        assertEquals(listOf("r1"), store.finishExpiredTurns(grace = 5.minutes))
    }

    @Test
    fun `each call finishes at most limit turns, and a negative or infinite grace or a limit below one is refused`(): Unit = runBlocking {
        listOf("r1", "r2", "r3").forEach { paused(it) }
        clock.set(at("10:31"))

        assertEquals(listOf("r1", "r2"), store.finishExpiredTurns(grace = Duration.ZERO, limit = 2))
        assertEquals(listOf("r3"), store.finishExpiredTurns(grace = Duration.ZERO, limit = 2))
        assertFailsWith<IllegalArgumentException> { store.finishExpiredTurns(grace = (-1).minutes) }
        assertFailsWith<IllegalArgumentException> { store.finishExpiredTurns(grace = Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { store.finishExpiredTurns(grace = Duration.ZERO, limit = 0) }
    }
}

/** A store that keeps only the members every store must implement, so the interface's default listing runs. */
private class ReadingOnlyStore(private val inner: ExecutionStore) : ExecutionStore {
    override suspend fun loadRun(runId: String): StoredRun? = inner.loadRun(runId)
    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> = inner.listResumableRuns(limit, afterRunId)
    override suspend fun saveRun(runId: String, status: RunStatus, state: kotlinx.serialization.json.JsonElement, expectedVersion: Long): Long =
        inner.saveRun(runId, status, state, expectedVersion)
    override suspend fun startStep(runId: String, step: StepKey, intent: kotlinx.serialization.json.JsonElement, expectedVersion: Long): Long =
        inner.startStep(runId, step, intent, expectedVersion)
    override suspend fun completeStep(runId: String, step: StepKey, result: kotlinx.serialization.json.JsonElement, expectedVersion: Long): Long =
        inner.completeStep(runId, step, result, expectedVersion)
    override suspend fun failStep(runId: String, step: StepKey, error: kotlinx.serialization.json.JsonElement, expectedVersion: Long): Long =
        inner.failStep(runId, step, error, expectedVersion)
    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: java.time.Instant,
        expectedVersion: Long,
    ): Long = inner.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion)
    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        inner.decideApproval(runId, approvalId, approved, decidedBy)
    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = inner.loadApproval(runId, approvalId)
    override suspend fun now(): java.time.Instant = inner.now()
}

class DefaultRunListingTest {
    @Test
    fun `a store that does not list its runs says so instead of finding none`(): Unit = runBlocking {
        val reading = ReadingOnlyStore(InMemoryExecutionStore())

        val refused = assertFailsWith<KaitConfigurationException> { reading.listRuns(limit = 10, idempotencyKey = "pay:1") }

        assertEquals("KAIT-E245", refused.code)
    }
}

class DefaultApprovalListingTest {
    @Test
    fun `the interface's listing reads what the in-memory store lists, page by page and filter by filter`(): Unit = runBlocking {
        val clock = TestClock(at("10:00"))
        val memory = InMemoryExecutionStore(maxRuns = 300, clock = clock)
        val reading = ReadingOnlyStore(memory)
        for (run in 0 until 230) {
            val runId = "run-%03d".format(run)
            val status = if (run % 7 == 0) RunStatus.Running else RunStatus.Waiting
            var version = memory.saveRun(runId, status, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
            for (approval in 0 until run % 3) {
                val binding = ApprovalBinding(runId, StepKey("s$approval", 0), "pay", "h", "p${run % 4}", "t${run % 2}", "v")
                version = memory.requestApproval(runId, "ap-$approval", binding, at("10:%02d".format(5 + run % 50)), version)
            }
            if (run % 11 == 0) memory.saveRun(runId, RunStatus.Finished, JsonObject(emptyMap()), version)
        }
        memory.decideApproval("run-001", "ap-0", approved = true, decidedBy = "bob")
        clock.set(at("10:20"))

        suspend fun pages(store: ExecutionStore, filter: suspend (ExecutionStore, ApprovalRecord?) -> List<ApprovalRecord>): List<ApprovalRecord> {
            val all = ArrayList<ApprovalRecord>()
            var after: ApprovalRecord? = null
            while (true) {
                val page = filter(store, after)
                if (page.isEmpty()) return all
                all += page
                after = page.last()
            }
        }
        val filters: List<suspend (ExecutionStore, ApprovalRecord?) -> List<ApprovalRecord>> = listOf(
            { store, after -> store.listApprovals(limit = 17, after = after) },
            { store, after -> store.listApprovals(limit = 5, after = after, tenant = "t1") },
            { store, after -> store.listApprovals(limit = 5, after = after, principal = "p2", expiresBefore = at("10:30")) },
            { store, after -> store.listApprovals(limit = 5, after = after, runId = "run-005") },
        )

        for (filter in filters) {
            val listed = pages(memory, filter)
            assertTrue(listed.isNotEmpty())
            assertEquals(listed, pages(reading, filter))
        }
        assertEquals(memory.listApprovals(limit = 1000).size, reading.listApprovals(limit = 1000).size)
    }
}
