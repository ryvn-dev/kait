@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The note an approver leaves with a decision: kept with the approval, and shown to nobody else. */
class ApprovalNoteTest {
    private val desk = ErrandDesk()
    private val store = InMemoryExecutionStore()
    private val agent = desk.agent(store, needsPerson = setOf("c"))

    private suspend fun asked(): String = assertIs<Turn.AwaitingApproval>(agent.start("go", Unit, "r1", owner = deskOwner)).approvals.single().approvalId

    @Test
    fun `a yes with a note runs the write and keeps the note, which is in no event and no model request`() = runTest {
        val id = asked()

        assertIs<Turn.Completed>(agent.resume("r1", Unit, deskOwner, ApprovalDecision.approve(id, by = "manager", note = "ticket 4711")))

        assertEquals("ticket 4711", store.loadApproval("r1", id)!!.note)
        assertEquals("c", desk.ran.single { it == "c" })
        assertFalse("ticket 4711" in store.eventsOf("r1").toString())
        assertFalse("ticket 4711" in desk.requests.toString())
        assertFalse("ticket 4711" in store.loadRun("r1")!!.run.state.toString())
    }

    @Test
    fun `a no with a message and a note tells the model the message alone`() = runTest {
        val id = asked()

        agent.decide("r1", deskOwner, ApprovalDecision.reject(id, by = "manager", message = "not this week", note = "ticket 4711"))
        assertIs<Turn.Completed>(agent.resume("r1", Unit, deskOwner))

        assertEquals("ticket 4711", store.loadApproval("r1", id)!!.note)
        assertContains(desk.requests.joinToString { it.messages.toString() }, "not this week")
        assertFalse("ticket 4711" in desk.requests.joinToString { it.messages.toString() })
    }

    @Test
    fun `a note of 1000 characters is kept, and a longer one, a blank one and one with a line break decide nothing`() = runTest {
        val id = asked()

        for (wrong in listOf("n".repeat(1001), " ", "line\nbreak", "bell\u0007")) {
            val refused = assertFailsWith<IllegalArgumentException> { ApprovalDecision.approve(id, by = "manager", note = wrong) }
            assertContains(refused.message!!, "1000")
            assertFailsWith<IllegalArgumentException> { store.decideApproval("r1", id, approved = true, decidedBy = "manager", note = wrong) }
        }
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        agent.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "manager", note = "n".repeat(1000)))
        assertEquals(1000, store.loadApproval("r1", id)!!.note!!.length)
    }

    @Test
    fun `the decision that stands keeps its note, and a refused approver leaves none`() = runTest {
        val id = asked()

        assertEquals(
            ExecutionConflictReason.ApproverRefused,
            assertFailsWith<ExecutionConflictException> {
                agent.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "alice", note = "my own"))
            }.reason,
        )
        assertNull(store.loadApproval("r1", id)!!.note)
        agent.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "manager", note = "first"))
        agent.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "manager", note = "second"))

        assertEquals("first", store.loadApproval("r1", id)!!.note)
    }

    @Test
    fun `a note to a child's approval is kept with that approval`() = runTest {
        val shop = Shop()
        fun parent() = shop.parent(store, shop.child(store, approval = true))
        val asked = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", Customer("alice"), "p1", owner = aliceOwner)).approvals.single()

        val decision = ApprovalDecision.approve(asked.approvalId, by = "manager-1", note = "ticket 4711")
        assertIs<Turn.Completed>(parent().resume("p1", Customer("alice"), aliceOwner, decision))

        val notes = store.loadRun(childRunId("p1", 0, 0))!!.approvals.map { it.note }
        assertEquals(listOf<String?>("ticket 4711"), notes)
        assertFalse("ticket 4711" in store.eventsOf("p1").toString() + store.eventsOf(childRunId("p1", 0, 0)))
    }

    @Test
    fun `a note over a store that cannot keep one is refused with the call to add, and a decision without one passes`() = runTest {
        val id = asked()
        val old = object : RunLeases by store {
            override suspend fun decideApproval(
                runId: String, approvalId: String, approved: Boolean, decidedBy: String, note: String,
                arguments: kotlinx.serialization.json.JsonObject?,
            ): ApprovalRecord? = super<RunLeases>.decideApproval(runId, approvalId, approved, decidedBy, note, arguments)
        }
        val over = desk.agent(old, needsPerson = setOf("c"))

        val refused = assertFailsWith<KaitConfigurationException> {
            over.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "manager", note = "ticket 4711"))
        }

        assertEquals("KAIT-E253", refused.code)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        over.decide("r1", deskOwner, ApprovalDecision.approve(id, by = "manager"))
        assertEquals(ApprovalState.Approved, store.loadApproval("r1", id)!!.state)
    }
}
