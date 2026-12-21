@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TurnDecisionTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): Turn.AwaitingApproval =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))

    @Test
    fun `pendingApprovals lists a paused turn's undecided approvals for its owner and writes nothing`() = runBlocking {
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2")))
        val turn = paused(script)
        val version = store.loadRun("r1")!!.run.version

        val listed = desk.agent(script.model(), store).pendingApprovals("r1", aliceOwner)

        assertEquals(turn.approvals.map { it.approvalId }, listed.map { it.approvalId })
        assertEquals(listOf("c1", "c2"), listed.map { it.toolCallId })
        assertEquals(listOf(bookingArguments("hotel-1", 200), bookingArguments("hotel-2", 200)), listed.map { it.arguments })
        assertEquals(turn.approvals.map { it.binding }, listed.map { it.binding })
        assertEquals(turn.approvals.map { it.expiresAt }, listed.map { it.expiresAt })
        assertEquals(version, store.loadRun("r1")!!.run.version)

        store.decideApproval("r1", turn.approvals.first().approvalId, approved = true, decidedBy = "manager-bob")
        assertEquals(listOf("c2"), desk.agent(script.model(), store).pendingApprovals("r1", aliceOwner).map { it.toolCallId })
        clock.set(at("10:30"))
        assertEquals(emptyList(), desk.agent(script.model(), store).pendingApprovals("r1", aliceOwner))
    }

    @Test
    fun `pendingApprovals and decide answer another owner's run as one that does not exist`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).approvals.single().approvalId
        val agent = desk.agent(script.model(), store)
        val mallory = TurnOwner("mallory", "acme")

        val reasons = listOf(
            assertFailsWith<ExecutionConflictException> { agent.pendingApprovals("r1", mallory) },
            assertFailsWith<ExecutionConflictException> { agent.pendingApprovals("missing", aliceOwner) },
            assertFailsWith<ExecutionConflictException> { agent.decide("r1", mallory, ApprovalDecision.approve(id, by = "manager-bob")) },
            assertFailsWith<ExecutionConflictException> { agent.decide("missing", aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")) },
        ).map { it.reason }

        assertEquals(List(4) { ExecutionConflictReason.RunNotFound }, reasons)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
    }

    @Test
    fun `decide records an approval without running anything and resume then runs the write once`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).approvals.single().approvalId

        val left = desk.agent(script.model(), store).decide("r1", aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        assertEquals(emptyList(), left)
        assertEquals(emptyList(), desk.ops)
        assertEquals(1, script.requests.size)
        assertEquals(ApprovalState.Approved, store.loadApproval("r1", id)!!.state)
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))
        assertEquals("done", done.result.text)
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a rejection's message given to decide reaches the model when another agent instance resumes`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).approvals.single().approvalId

        desk.agent(script.model(), store).decide("r1", aliceOwner, ApprovalDecision.reject(id, by = "manager-bob", message = "Too expensive"))
        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertEquals(emptyList(), desk.ops)
        val told = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(told.isError)
        assertTrue("was denied: Too expensive" in told.text && "manager-bob" !in told.text, told.text)
        assertEquals(told.text, done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertEquals(ApprovalState.Denied, store.loadApproval("r1", id)!!.state)
    }

    @Test
    fun `decide refuses a decider the tool's approver rule refuses and records nothing`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).approvals.single().approvalId
        val version = store.loadRun("r1")!!.run.version

        val refused = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).decide("r1", aliceOwner, ApprovalDecision.reject(id, by = "alice", message = "No"))
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        assertEquals(version, store.loadRun("r1")!!.run.version)
    }

    @Test
    fun `pendingApprovals and decide refuse a finished run`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script).approvals.single().approvalId
        desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        val agent = desk.agent(script.model(), store)

        assertEquals(
            ExecutionConflictReason.RunFinished,
            assertFailsWith<ExecutionConflictException> { agent.pendingApprovals("r1", aliceOwner) }.reason,
        )
        assertEquals(
            ExecutionConflictReason.RunFinished,
            assertFailsWith<ExecutionConflictException> { agent.decide("r1", aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")) }.reason,
        )
    }
}
