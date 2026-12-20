@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ParityApprovalTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = BookingDesk()
    private val alice = Traveller("alice", "bearer-1")
    private val quote = HotelQuote("quote-7@1", 240, at("12:00"))

    private suspend fun process(traveller: Traveller = alice, quote: HotelQuote = this.quote) =
        desk.agent(FakeModel.ofSteps(planHotel()), clock).runScope(store, RUN, traveller) { bookHotel(traveller, quote) }

    private suspend fun waiting(): ApprovalRecord = assertIs<ApprovalCall.Waiting>(process()).approval

    @Test
    fun `resuming while approval is still pending waits again and never runs the tool`() = runTest {
        val pending = waiting()

        val again = process()

        assertIs<ApprovalCall.Waiting>(again)
        assertEquals(pending.approvalId, again.approval.approvalId)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approved call executes exactly once across repeated resumes`() = runTest {
        val pending = waiting()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager")

        val first = process()
        val second = process()

        assertIs<ApprovalCall.Done>(first)
        assertIs<ApprovalCall.Done>(second)
        assertEquals(first.result.text, second.result.text)
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `a rejected call never runs and the denial is replayed on resume`() = runTest {
        val pending = waiting()
        store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "manager")

        val first = process()
        val second = process()

        assertIs<ApprovalCall.Done>(first)
        assertEquals(ToolCallOutcome.Rejected, first.result.outcome)
        assertIs<ApprovalCall.Done>(second)
        assertEquals(first.result.text, second.result.text)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `approval for one principal does not authorize another principal`() = runTest {
        val pending = waiting()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager")
        desk.mayBook["bob"] = true

        val asBob = process(traveller = Traveller("bob", "bearer-2"))

        assertIs<ApprovalCall.Waiting>(asBob)
        assertNotEquals(pending.approvalId, asBob.approval.approvalId)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `changed terms after approval require a fresh approval`() = runTest {
        val pending = waiting()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager")

        val changed = process(quote = HotelQuote("quote-7@2", 200, at("13:00")))

        assertIs<ApprovalCall.Waiting>(changed)
        assertNotEquals(pending.approvalId, changed.approval.approvalId)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `a decision cannot be changed after it is recorded`() = runTest {
        val pending = waiting()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager")

        assertFailsWith<ExecutionConflictException> {
            store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "other-manager")
        }
        val done = process()
        assertIs<ApprovalCall.Done>(done)
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `an expired approval is not executed and a fresh approval is requested`() = runTest {
        val pending = waiting()
        clock.set(quote.expiresAt)

        assertFailsWith<ExecutionConflictException> {
            store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager")
        }
        val resumed = process(quote = HotelQuote("quote-7@2", 240, at("13:00")))

        assertIs<ApprovalCall.Waiting>(resumed)
        assertNotEquals(pending.approvalId, resumed.approval.approvalId)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `the waiting approval names the exact tool and arguments awaiting decision`() = runTest {
        val pending = waiting()

        assertEquals("create_booking", pending.binding.toolName)
        assertTrue(pending.binding.argumentsHash.isNotBlank())
        assertEquals("alice", pending.binding.principal)
    }

    private companion object {
        const val RUN = "parity-approval-1"
    }
}
