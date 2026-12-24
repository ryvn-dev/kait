@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.finishRun
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a parent answers to a decision for an approval of a child run: what is true of the parent, as the store holds it,
 * and never that the parent finished or is missing because the child did.
 */
class EndedDelegationTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val shop = Shop()

    private fun allowing(over: ExecutionStore = store): Agent<Customer> = shop.parent(over, shop.child(over, approval = true))

    /** The parent whose own check now refuses the delegation; the refusal fails its turn when [strict]. */
    private fun refusing(
        over: ExecutionStore,
        below: Agent<Customer> = shop.child(over, approval = true),
        strict: Boolean = true,
    ): Agent<Customer> =
        shop.parent(over, below, allow = { _, _ -> ToolDecision.Deny("no more delegation") }) { throwOnToolError = strict }

    /** The [store] as a process sees it that loses the connection at the save that finishes [run], once stored or [before]. */
    private fun losing(run: String, before: Boolean = false): RunLeases =
        losingWhen(before) { runId, status -> runId == run && status == RunStatus.Finished }

    /** The [store] as a process sees it whose saves that are [lost] throw, once stored or [before]. */
    private fun losingWhen(before: Boolean, lost: suspend (runId: String, status: RunStatus) -> Boolean): RunLeases =
        object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
                val losing = lost(runId, status)
                if (losing && before) throw IOException("connection reset")
                return store.saveRun(runId, status, state, expectedVersion).also { if (losing) throw IOException("connection reset") }
            }
        }

    private suspend fun Agent<Customer>.paused(): String =
        assertIs<Turn.AwaitingApproval>(start("Buy", alice, "r1", owner = aliceOwner)).approvals.single().approvalId

    private fun approve(alias: String) = ApprovalDecision.approve(alias, by = "manager-bob")

    private suspend fun statuses(vararg runs: String = arrayOf("r1", child)) = runs.map { store.loadRun(it)?.run?.status }

    /** The summary and the events of run r1's record, without the leases each call takes to look at the run. */
    private suspend fun recordBesideLeases(): Pair<JsonElement, List<JsonElement>> {
        val record = store.runRecord("r1")
        return record.getValue("summary") to record.getValue("events").jsonArray
            .filterNot { it.jsonObject.getValue("kind").jsonPrimitive.content.startsWith("lease.") }
    }

    /** Every public way a decision for run r1 is passed. */
    private fun calls(agent: Agent<Customer>): Map<String, suspend (ApprovalDecision) -> Unit> = mapOf(
        "resume" to { decision -> agent.resume("r1", alice, aliceOwner, decision) },
        "streamResume" to { decision -> agent.streamResume("r1", alice, aliceOwner, decision).toList() },
        "decide" to { decision -> agent.decide("r1", aliceOwner, decision) },
        "decideAsApprover" to { decision -> agent.decideAsApprover("r1", decision) },
    )

    /** Asserts that [refused] says run r1 no longer waits for [alias], how it stands and what to do, and names no child run. */
    private suspend fun assertNoLongerAwaited(refused: KaitException, alias: String, case: String) {
        val message = refused.message!!
        assertEquals("KAIT-E139", refused.code, "$case: $message")
        assertTrue("Run 'r1' no longer waits for approval '$alias'" in message, "$case: $message")
        assertTrue("its status is ${store.loadRun("r1")!!.run.status}: resume it without this decision" in message, "$case: $message")
        assertFalse("kait:child:" in message, "$case: $message")
        val causes = generateSequence(refused.cause) { it.cause }.toList()
        assertTrue(causes.isNotEmpty() && causes.any { "kait:child:" in it.message!! }, "$case: the cause names the child's run: $causes")
    }

    /** Asserts that every call says run r1 finished; an approver who is not the owner learns nothing of a run past its approval. */
    private suspend fun assertRootFinished(agent: Agent<Customer>, alias: String) {
        for ((name, call) in calls(agent)) {
            val finished = assertFailsWith<ExecutionConflictException>(name) { call(approve(alias)) }
            val expected = if (name == "decideAsApprover") ExecutionConflictReason.RunNotFound else ExecutionConflictReason.RunFinished
            assertEquals(expected to "r1", finished.reason to finished.runId, name)
        }
        val without = assertFailsWith<ExecutionConflictException> { agent.resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.RunFinished to "r1", without.reason to without.runId)
    }

    @Test
    fun `a decision for a child whose end was stored and not answered says the parent waits and how to go on`() = runBlocking {
        val alias = allowing().paused()
        assertFailsWith<IOException> { refusing(losing(child)).resume("r1", alice, aliceOwner) }
        assertEquals(listOf<RunStatus?>(RunStatus.Waiting, RunStatus.Finished), statuses())
        val version = store.loadRun("r1")!!.run.version
        val record = recordBesideLeases()

        for ((name, call) in calls(allowing())) {
            assertNoLongerAwaited(assertFailsWith<KaitException>(name) { call(approve(alias)) }, alias, name)
        }

        assertEquals(RunStatus.Waiting to version, store.loadRun("r1")!!.run.let { it.status to it.version })
        assertEquals(emptyList(), allowing().pendingApprovals("r1", aliceOwner))
        assertEquals(emptyList(), shop.reserved)
        assertEquals(record, recordBesideLeases())
        assertIs<Turn.Completed>(allowing().resume("r1", alice, aliceOwner))
        assertEquals(listOf<RunStatus?>(RunStatus.Finished, RunStatus.Finished), statuses())
        assertEquals(emptyList(), shop.reserved)
        assertRootFinished(allowing(), alias)
    }

    @Test
    fun `a decision for a child whose end was not stored is recorded and its write runs once`() = runBlocking {
        val alias = allowing().paused()
        assertFailsWith<IOException> { refusing(losing(child, before = true)).resume("r1", alice, aliceOwner) }
        assertEquals(listOf<RunStatus?>(RunStatus.Waiting, RunStatus.Waiting), statuses())

        val done = assertIs<Turn.Completed>(allowing().resume("r1", alice, aliceOwner, approve(alias)))

        assertEquals("parent got: reserved the lamp", done.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
        assertRootFinished(allowing(), alias)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a decision recorded before the child was given up counts as applied, and a contrary one is refused`() = runBlocking {
        val alias = allowing().paused()
        assertFailsWith<IOException> { refusing(losing(child)).resume("r1", alice, aliceOwner, approve(alias)) }
        assertEquals(listOf<RunStatus?>(RunStatus.Waiting, RunStatus.Finished), statuses())

        val contrary = ApprovalDecision.reject(alias, by = "manager-bob", message = "No.")
        assertNoLongerAwaited(assertFailsWith<KaitException> { allowing().resume("r1", alice, aliceOwner, contrary) }, alias, "contrary")
        assertEquals(emptyList(), allowing().decide("r1", aliceOwner, approve(alias)))
        assertIs<Turn.Completed>(allowing().resume("r1", alice, aliceOwner, approve(alias)))

        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `the same decision passed again after the child used it finishes the turn and runs nothing twice`() = runBlocking {
        val cases = listOf<Pair<(String) -> ApprovalDecision, List<String>>>(
            ::approve to listOf("lamp"),
            { alias: String -> ApprovalDecision.reject(alias, by = "manager-bob", message = "Too many lamps.") } to emptyList(),
        )
        for ((decision, reserved) in cases) {
            EndedDelegationTest().run {
                val alias = allowing().paused()
                // The parent's save of the child's answer is lost: the child is finished and the parent still waits on it.
                val losing = losingWhen(before = true) { runId, _ ->
                    runId == "r1" && store.loadRun(child)!!.run.status == RunStatus.Finished
                }
                assertFailsWith<IOException> { allowing(losing).resume("r1", alice, aliceOwner, decision(alias)) }
                assertEquals(listOf<RunStatus?>(RunStatus.Running, RunStatus.Finished), statuses())
                assertEquals(reserved, shop.reserved)

                val done = assertIs<Turn.Completed>(allowing().resume("r1", alice, aliceOwner, decision(alias)))

                if (reserved.isEmpty()) assertTrue("Too many lamps." in done.result.text, done.result.text)
                assertEquals(reserved, shop.reserved)
            }
        }
    }

    @Test
    fun `a parent whose own end was stored and not answered is finished for every later call`() = runBlocking {
        val alias = allowing().paused()
        assertFailsWith<IOException> { allowing(losing("r1")).resume("r1", alice, aliceOwner, approve(alias)) }
        assertEquals(listOf<RunStatus?>(RunStatus.Finished, RunStatus.Finished), statuses())

        assertRootFinished(allowing(), alias)

        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a parent that finishes with its child while a decision is recorded is told as finished`() = runBlocking {
        val alias = allowing().paused()
        val racing = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun decideApproval(
                runId: String,
                approvalId: String,
                approved: Boolean,
                decidedBy: String,
                approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
            ): ApprovalRecord? {
                for (run in listOf("r1", child)) store.withRunLease(run) { store.finishRun(run) }
                return store.decideApproval(runId, approvalId, approved, decidedBy, approvers)
            }
        }

        val refused = assertFailsWith<ExecutionConflictException> { allowing(racing).decide("r1", aliceOwner, approve(alias)) }

        assertEquals(ExecutionConflictReason.RunFinished to "r1", refused.reason to refused.runId)
        assertEquals(store.loadRun("r1")!!.run.version, refused.actualVersion)
    }

    @Test
    fun `a decision for an agent two levels down that ended is told for the root alone`() = runBlocking {
        for (strict in listOf(true, false)) {
            EndedDelegationTest().run {
                val grandchild = childRunId(child, 0, 0)
                val alias = shop.parent(store, allowing()).paused()
                val lost = losing(grandchild)
                assertFailsWith<IOException> { shop.parent(lost, refusing(lost, strict = strict)).resume("r1", alice, aliceOwner) }
                assertEquals(RunStatus.Finished, store.loadRun(grandchild)!!.run.status)
                assertTrue(statuses().none { it == RunStatus.Finished }, "strict $strict: ${statuses()}")

                for ((name, call) in calls(shop.parent(store, allowing())).filterKeys { strict || it != "decideAsApprover" }) {
                    assertNoLongerAwaited(assertFailsWith<KaitException>(name) { call(approve(alias)) }, alias, "strict $strict: $name")
                }

                assertIs<Turn.Completed>(shop.parent(store, allowing()).resume("r1", alice, aliceOwner))
                assertEquals(emptyList(), shop.reserved)
            }
        }
    }

    @Test
    fun `a decision for a child the store no longer has says so, and the parent can be ended`() = runBlocking {
        val alias = allowing().paused()
        val root = store.loadRun("r1")!!.run
        val without = InMemoryExecutionStore(clock = clock)
        without.withRunLease("r1") { without.saveRun("r1", RunStatus.Waiting, root.state, RunSnapshot.NO_VERSION) }

        val refused = assertFailsWith<KaitException> { allowing(without).resume("r1", alice, aliceOwner, approve(alias)) }

        assertNoLongerAwaited(refused, alias, "gone")
        assertTrue("gone from the execution store" in refused.message!! && "finishRun" in refused.message!!, refused.message)
        val gone = assertFailsWith<ExecutionConflictException> { allowing(without).resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.RunNotFound to child, gone.reason to gone.runId)
        without.withRunLease("r1") { without.finishRun("r1") }
        assertEquals(RunStatus.Finished, without.loadRun("r1")!!.run.status)
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a rejection while another worker holds the child can be passed again`() = runBlocking {
        val alias = allowing().paused()
        val rejection = ApprovalDecision.reject(alias, by = "manager-bob", message = "Too many lamps.")
        val held = CompletableDeferred<Unit>()
        val worker = launch {
            store.withRunLease(child) {
                held.complete(Unit)
                awaitCancellation()
            }
        }
        held.await()

        val busy = assertFailsWith<ExecutionConflictException> { allowing().decide("r1", aliceOwner, rejection) }

        assertEquals(listOf(ExecutionConflictReason.StepRunning, "r1", alias, null), listOf(busy.reason, busy.runId, busy.approvalId, busy.step))
        assertTrue("same decision again later" in busy.message!! && "kait:child:" !in busy.message!!, busy.message)
        worker.cancelAndJoin()
        assertEquals(emptyList(), allowing().decide("r1", aliceOwner, rejection))
        val done = assertIs<Turn.Completed>(allowing().resume("r1", alice, aliceOwner))
        assertTrue("Too many lamps." in done.result.text, done.result.text)
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a refused decision for an open child is the parent's, under the alias it shows`() = runBlocking {
        val alias = allowing().paused()
        suspend fun conflict(decision: ApprovalDecision): ExecutionConflictException {
            val refused = assertFailsWith<ExecutionConflictException> { allowing().decide("r1", aliceOwner, decision) }
            assertEquals(listOf("r1", alias), listOf(refused.runId, refused.approvalId))
            assertFalse("kait:child:" in refused.message!!, refused.message)
            return refused
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, conflict(ApprovalDecision.approve(alias, by = "alice")).reason)
        assertEquals(listOf(alias), allowing().pendingApprovals("r1", aliceOwner).map { it.approvalId })
        clock.set(at("10:31"))
        assertEquals(ExecutionConflictReason.ApprovalExpired, conflict(approve(alias)).reason)

        val open = shop.parent(store, shop.child(store, approval = true))
        val second = assertIs<Turn.AwaitingApproval>(open.start("Buy", alice, "r2", owner = aliceOwner)).approvals.single().approvalId
        open.decide("r2", aliceOwner, approve(second))
        val decided = assertFailsWith<ExecutionConflictException> {
            open.decide("r2", aliceOwner, ApprovalDecision.reject(second, by = "manager-bob", message = "No."))
        }
        assertEquals(listOf(ExecutionConflictReason.ApprovalDecided, "r2", second), listOf(decided.reason, decided.runId, decided.approvalId))
    }
}
