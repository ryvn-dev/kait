@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class TurnDecisionsTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): List<String> =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book", context = alice, runId = "r1", owner = aliceOwner))
            .approvals.map { it.approvalId }

    @Test
    fun `a rejection by a decider the rule refuses writes nothing into the run`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).single()
        val before = store.loadRun("r1")!!.run

        val refused = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.reject(id, by = "intern", message = "Not this one"))
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(before.version, store.loadRun("r1")!!.run.version)
        assertEquals(before.state, store.loadRun("r1")!!.run.state)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
    }

    @Test
    fun `decisions are checked together, so none is recorded when one is refused`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        val (one, two) = paused(script)

        val refused = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(one, by = "manager-bob"), ApprovalDecision.approve(two, by = "intern"))
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", one)!!.state)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", two)!!.state)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `when another decider records a later decision first, the earlier ones stay recorded and resume throws`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        val (one, two) = paused(script)

        val raced = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), DecidedFirstBy(store, two, "manager-eve"))
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(one, by = "manager-bob"), ApprovalDecision.approve(two, by = "manager-bob"))
        }

        assertEquals(ExecutionConflictReason.ApprovalDecided, raced.reason)
        assertEquals(two, raced.approvalId)
        assertEquals(ApprovalState.Approved, store.loadApproval("r1", one)!!.state)
        assertEquals("manager-eve", store.loadApproval("r1", two)!!.decidedBy)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a decision given while another process runs the turn does not fail that process's write`() = runBlocking {
        withTimeout(30.seconds) {
            val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
            val (one, two) = paused(script)
            store.decideApproval("r1", one, approved = true, decidedBy = "manager-bob")
            store.decideApproval("r1", two, approved = false, decidedBy = "manager-bob")
            val started = StartedSignal(store)
            val hold = CompletableDeferred<Unit>()
            desk.hold = hold

            val running = async { desk.agent(script.model(), started).resume("r1", alice, aliceOwner) }
            started.written.await()
            val late = runCatching {
                desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.reject(two, by = "manager-bob", message = "One is enough"))
            }
            hold.complete(Unit)

            assertIs<Turn.Completed>(running.await())
            assertEquals(ExecutionConflictReason.StepRunning, assertIs<ExecutionConflictException>(late.exceptionOrNull()).reason)
            assertEquals(listOf("book hotel-1"), desk.ops)
        }
    }
}

/** Lets [decider] deny approval [approvalId] just before the resumer's own decision on it is recorded. */
internal class DecidedFirstBy(
    private val store: ExecutionStore,
    private val approvalId: String,
    private val decider: String,
) : ExecutionStore by store {
    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? {
        if (approvalId == this.approvalId) store.decideApproval(runId, approvalId, approved = false, decidedBy = decider)
        return store.decideApproval(runId, approvalId, approved, decidedBy, approvers)
    }
}
