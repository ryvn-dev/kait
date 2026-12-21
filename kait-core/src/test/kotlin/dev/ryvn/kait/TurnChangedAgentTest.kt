@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TurnChangedAgentTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun pausedBooking(script: TurnScript): String =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
            .approvals.single().approvalId

    @Test
    fun `a denied write whose tool no longer needs a person is refused with a code and never runs`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = pausedBooking(script)
        store.decideApproval("r1", id, approved = false, decidedBy = "manager-bob")

        val changed = assertFailsWith<KaitConfigurationException> {
            desk.agent(script.model(), store, booking = BookingTool.Plain).resume("r1", alice, aliceOwner)
        }

        assertEquals("KAIT-E221", changed.code)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a paused write whose tool is gone is refused with a code`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = pausedBooking(script)
        store.decideApproval("r1", id, approved = true, decidedBy = "manager-bob")

        val gone = assertFailsWith<KaitConfigurationException> {
            desk.agent(script.model(), store, booking = BookingTool.Missing).resume("r1", alice, aliceOwner)
        }

        assertEquals("KAIT-E221", gone.code)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a declaration tightened between pause and resume refuses the resume and runs nothing`() = runBlocking {
        val script = TurnScript(calls(book("c1"), note("c2", "late arrival")))
        val paused = assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner))
        val id = paused.approvals.single().approvalId
        store.decideApproval("r1", id, approved = true, decidedBy = "manager-bob")

        val tightened = assertFailsWith<KaitConfigurationException> {
            desk.agent(script.model(), store, noteNeedsPerson = true).resume("r1", alice, aliceOwner)
        }

        assertEquals("KAIT-E221", tightened.code)
        assertEquals(emptyList(), desk.ops)

        val done = assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))
        assertEquals("done", done.result.text)
        assertEquals(listOf("book hotel-1", "note late arrival"), desk.ops)
    }

    @Test
    fun `a decision for a tool the resuming agent does not declare is refused and recorded nowhere`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = pausedBooking(script)

        val undeclared = assertFailsWith<KaitConfigurationException> {
            desk.agent(script.model(), store, booking = BookingTool.Plain).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertEquals("KAIT-E221", undeclared.code)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        assertEquals(emptyList(), desk.ops)
    }
}
