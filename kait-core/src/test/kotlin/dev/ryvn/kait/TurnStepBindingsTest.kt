@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TurnStepBindingsTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun approvedPair(script: TurnScript) {
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book both", context = alice, runId = "r1", owner = aliceOwner))
        assertEquals(2, paused.approvals.size)
        paused.approvals.forEach { store.decideApproval("r1", it.approvalId, approved = true, decidedBy = "manager-bob") }
    }

    @Test
    fun `a binding that changed while the turn waited refuses the step before any write`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), note("c2", "late arrival"), book("c3", hotel = "hotel-2")))
        approvedPair(script)
        desk.catalog = "#2"

        val refused = assertFailsWith<ExecutionConflictException> { desk.agent(script.model(), store).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
        assertEquals("What differs from the recorded call: domain version.", refused.suppressed.single().message)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `resuming with the approver's context books nothing and names the principal as what differs`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        approvedPair(script)

        val refused = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", Customer("manager-bob"), aliceOwner)
        }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
        assertEquals("What differs from the recorded call: principal.", refused.suppressed.single().message)
        assertTrue("not of the approver" in refused.message!!, refused.message)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a write that changes a later sibling's binding never pauses the step midway`() = runBlocking {
        desk.bookingChangesCatalog = true
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        approvedPair(script)

        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))

        assertEquals(listOf("book hotel-1"), desk.ops)
        val (first, second) = done.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals("booked hotel-1 for 200", first.text)
        assertTrue(second.isError)
        assertTrue("KAIT-E126" in second.text && "changed" in second.text, second.text)
    }
}
