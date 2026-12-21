@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TurnApproverTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): PendingApproval =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
            .approvals.single()

    private suspend fun reason(block: suspend () -> Unit): ExecutionConflictReason =
        assertFailsWith<ExecutionConflictException> { block() }.reason

    @Test
    fun `an approver the rule accepts lists the pending approval with its arguments, without being the owner`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)

        val listed = desk.agent(script.model(), store).pendingApprovalsFor("r1", pending.approvalId, approver = "manager-bob")

        assertEquals(listOf(pending.approvalId), listed.map { it.approvalId })
        assertEquals(bookingArguments("hotel-1", 200), listed.single().arguments)
        assertEquals(pending.binding, listed.single().binding)
    }

    @Test
    fun `a principal the rule refuses, a missing run and an approval id the run does not have are all RunNotFound`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        val agent = desk.agent(script.model(), store)

        val reasons = listOf(
            reason { agent.pendingApprovalsFor("r1", pending.approvalId, approver = "alice") },
            reason { agent.pendingApprovalsFor("missing", pending.approvalId, approver = "manager-bob") },
            reason { agent.pendingApprovalsFor("r1", "not-an-approval", approver = "manager-bob") },
            reason { agent.decideAsApprover("r1", ApprovalDecision.approve(pending.approvalId, by = "alice")) },
            reason { agent.decideAsApprover("missing", ApprovalDecision.approve(pending.approvalId, by = "manager-bob")) },
            reason { agent.decideAsApprover("r1", ApprovalDecision.approve("not-an-approval", by = "manager-bob")) },
        )

        assertEquals(List(6) { ExecutionConflictReason.RunNotFound }, reasons)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", pending.approvalId)!!.state)
    }

    @Test
    fun `an approver's decision is recorded without running anything and the owner's resume runs the write once`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)

        val left = desk.agent(script.model(), store).decideAsApprover("r1", ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))

        assertEquals(emptyList(), left)
        assertEquals(emptyList(), desk.ops)
        assertEquals("manager-bob", store.loadApproval("r1", pending.approvalId)!!.decidedBy)
        assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `the same decision twice counts once, and a contrary one is ApprovalDecided`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        val agent = desk.agent(script.model(), store)

        agent.decideAsApprover("r1", ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        agent.decideAsApprover("r1", ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        val contrary = reason { agent.decideAsApprover("r1", ApprovalDecision.reject(pending.approvalId, by = "manager-bob", message = "No")) }

        assertEquals(ExecutionConflictReason.ApprovalDecided, contrary)
        assertEquals(ApprovalState.Approved, store.loadApproval("r1", pending.approvalId)!!.state)
    }

    @Test
    fun `a finished turn is RunFinished only for an approver the rule accepts`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val pending = paused(script)
        desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        val agent = desk.agent(script.model(), store)

        assertEquals(ExecutionConflictReason.RunFinished, reason { agent.pendingApprovalsFor("r1", pending.approvalId, approver = "manager-eve") })
        assertEquals(ExecutionConflictReason.RunNotFound, reason { agent.pendingApprovalsFor("r1", pending.approvalId, approver = "alice") })
    }
}
