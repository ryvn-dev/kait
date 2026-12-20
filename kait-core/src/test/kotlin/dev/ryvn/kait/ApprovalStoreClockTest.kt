@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class ApprovalStoreClockTest {
    private val storeClock = TestClock(at("11:00"))
    private val agentClock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = storeClock)
    private val desk = BookingDesk()
    private val alice = Traveller("alice", "bearer-1")
    private val quote = HotelQuote("quote-7@1", 240, at("12:00"))

    private suspend fun process(run: String = RUN, model: FakeModel = FakeModel.ofSteps()): ApprovalCall =
        desk.agent(model, agentClock).runScope(store, run, alice) { bookHotel(alice, quote) }

    private suspend fun approved() {
        val pending = assertIs<ApprovalCall.Waiting>(process(model = FakeModel.ofSteps(planHotel())))
        storeClock.set(at("11:30"))
        store.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "manager-bob")
    }

    @Test
    fun `an approval the store clock says expired is not used though the agent clock says it is valid`() = runTest {
        approved()
        storeClock.set(at("12:30"))

        val expired = assertFailsWith<ExecutionConflictException> { process() }

        assertEquals(ExecutionConflictReason.ApprovalExpired, expired.reason)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approval the store clock says is valid is used though the agent clock is past its expiry`() = runTest {
        approved()
        agentClock.set(at("12:30"))

        val done = assertIs<ApprovalCall.Done>(process())

        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `a new approval is requested against the store clock`() = runTest {
        agentClock.set(at("12:30"))

        val pending = assertIs<ApprovalCall.Waiting>(process(model = FakeModel.ofSteps(planHotel())))

        assertEquals(at("12:00"), pending.approval.expiresAt)
        agentClock.set(at("11:00"))
        storeClock.set(at("12:30"))
        assertFailsWith<IllegalArgumentException> { process("other-run", FakeModel.ofSteps(planHotel())) }
    }

    private companion object {
        const val RUN = "booking-store-clock"
    }
}
