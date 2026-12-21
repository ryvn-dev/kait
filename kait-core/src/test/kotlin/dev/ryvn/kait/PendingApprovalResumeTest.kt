@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingApprovalResumeTest {

    @Test
    fun `a run restarted while waiting for approval resumes from the same snapshot`() = runTest {
        val clock = TestClock(at("11:00"))
        val store = InMemoryExecutionStore(clock = clock)
        val desk = BookingDesk()
        val alice = Traveller("alice", "bearer-1")
        val quote = HotelQuote("quote-7@1", 240, at("12:00"))
        val waiting = desk.agent(FakeModel.ofSteps(planHotel()), clock).runScope(store, RUN, alice) {
            bookHotel(alice, quote)
        }
        assertIs<ApprovalCall.Waiting>(waiting)
        val snapshot = store.loadRun(RUN)!!.run

        val restartedModel = FakeModel.ofSteps()
        val restarted = desk.agent(restartedModel, clock)
        val found = store.listResumableRuns(limit = 10)
        store.decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val resumed = restarted.runScope(store, RUN, Traveller("alice", "bearer-2")) { bookHotel(alice, quote) }
        val again = restarted.runScope(store, RUN, Traveller("alice", "bearer-3")) { bookHotel(alice, quote) }

        val searches = desk.searches
        val bookings = desk.bookings
        assertEquals(RunStatus.Waiting, snapshot.status)
        assertEquals(listOf(RUN to snapshot.version), found.map { it.runId to it.version })
        assertEquals(snapshot.state, found.single().state)
        assertEquals(
            ApprovalBinding(
                RUN, BOOK, "create_booking", canonicalArgumentsHash(bookingArguments("hotel-1", 240)),
                "alice", "acme", "quote-7@1",
            ),
            waiting.approval.binding,
        )
        assertTrue(restartedModel.requests.isEmpty(), "the model was asked again for steps before the approval")
        assertIs<ApprovalCall.Done>(resumed)
        assertEquals(ToolCallOutcome.Completed, resumed.result.outcome)
        assertEquals("booked hotel-1 for 240", resumed.result.text)
        assertIs<ApprovalCall.Done>(again)
        assertEquals("booked hotel-1 for 240", again.result.text)
        assertEquals(listOf(BookingRequest("hotel-1", 240)), desk.booked.toList())
        assertEquals(1, searches.get())
        assertEquals(1, bookings.get())
    }

    @Test
    fun `an approval for an expired quote is not reused on resume`() = runTest {
        val clock = TestClock(at("11:00"))
        val store = InMemoryExecutionStore(clock = clock)
        val desk = BookingDesk()
        val alice = Traveller("alice", "bearer-1")
        val first = desk.agent(FakeModel.ofSteps(planHotel()), clock).runScope(store, RUN, alice) {
            bookHotel(alice, HotelQuote("quote-7@1", 240, at("12:00")))
        }
        assertIs<ApprovalCall.Waiting>(first)
        clock.set(at("11:30"))
        store.decideApproval(RUN, first.approval.approvalId, approved = true, decidedBy = "manager-bob")

        clock.set(at("12:05"))
        val refreshed = HotelQuote("quote-7@2", 250, at("13:00"))
        val afterExpiry = desk.agent(FakeModel.ofSteps(), clock).runScope(store, RUN, alice) { bookHotel(alice, refreshed) }

        assertIs<ApprovalCall.Waiting>(afterExpiry)
        assertNotEquals(first.approval.approvalId, afterExpiry.approval.approvalId)
        assertEquals(ApprovalState.Pending, afterExpiry.approval.state)
        assertEquals("quote-7@2", afterExpiry.approval.binding.domainVersion)
        assertEquals(canonicalArgumentsHash(bookingArguments("hotel-1", 250)), afterExpiry.approval.binding.argumentsHash)
        assertEquals(ApprovalState.Approved, store.loadApproval(RUN, first.approval.approvalId)!!.state)

        clock.set(at("12:10"))
        store.decideApproval(RUN, afterExpiry.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val changed = desk.agent(FakeModel.ofSteps(), clock).runScope(store, RUN, alice) {
            bookHotel(alice, HotelQuote("quote-7@2", 260, at("13:00")))
        }

        assertIs<ApprovalCall.Waiting>(changed)
        assertNotEquals(afterExpiry.approval.approvalId, changed.approval.approvalId)
        assertEquals(canonicalArgumentsHash(bookingArguments("hotel-1", 260)), changed.approval.binding.argumentsHash)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK), "the booking step was started on an approval that does not cover it")
        val bookings = desk.bookings
        assertEquals(0, bookings.get())
    }

    private companion object {
        const val RUN = "booking-1"
    }
}
