@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TurnApprovalReferenceTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(maxRuns = 3, clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript, runId: String = "r1"): PendingApproval =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = runId, owner = aliceOwner))
            .approvals.single()

    @Test
    fun `every view of a pending approval carries the reference the store issued, and the agent resolves it`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2")))
        val agent = desk.agent(script.model(), store)
        val started = assertIs<Turn.AwaitingApproval>(agent.start("Book both", context = alice, runId = "r1", owner = aliceOwner)).approvals
        val (first, second) = started

        val views = listOf(
            started,
            agent.pendingApprovals("r1", aliceOwner),
            agent.pendingApprovalsFor("r1", first.approvalId, approver = "manager-bob"),
        )

        val references = started.map { assertNotNull(it.reference) }
        assertEquals(listOf(store.approvalReference("r1", first.approvalId), store.approvalReference("r1", second.approvalId)), references)
        views.forEach { view -> assertEquals(references, view.map { it.reference }) }
        assertEquals(store.loadApproval("r1", first.approvalId), agent.approvalByReference(references[0]))
        val left = agent.decideAsApprover("r1", ApprovalDecision.approve(first.approvalId, by = "manager-bob"))
        assertEquals(listOf(references[1]), left.map { it.reference })
        assertTrue("reference=" in first.toString())
    }

    @Test
    fun `a reference another store issued, or one of an evicted run, resolves to nothing`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val reference = assertNotNull(paused(script).reference)
        val elsewhere = InMemoryExecutionStore(clock = clock)

        assertNull(desk.agent(script.model(), elsewhere).approvalByReference(reference))
        assertNull(desk.agent(script.model(), store).approvalByReference("not-a-reference"))
        val run = store.loadRun("r1")!!.run
        store.withRunLease("r1") { store.saveRun("r1", RunStatus.Finished, run.state, run.version) }
        repeat(store.maxRuns) { store.saveRun("filler-$it", RunStatus.Finished, JsonPrimitive("filler"), RunSnapshot.NO_VERSION) }
        assertNull(store.loadRun("r1"))
        assertNull(store.approvalByReference(reference))
    }

    @Test
    fun `an agent without an execution store cannot resolve a reference`(): Unit = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript().model(), store = null, booking = BookingTool.Plain).approvalByReference("any")
        }
        assertEquals("KAIT-E220", refused.code)
    }
}
