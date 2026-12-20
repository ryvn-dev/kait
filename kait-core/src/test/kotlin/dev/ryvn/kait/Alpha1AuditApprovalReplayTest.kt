@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class Alpha1AuditApprovalReplayTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = BookingDesk()

    private suspend fun book(traveller: Traveller, tenant: String, hotel: String, price: Int): ApprovalCall =
        desk.agent(FakeModel.ofSteps(), clock).runScope(store, RUN, traveller) {
            callAfterApproval(
                id = BOOK.id,
                version = BOOK.version,
                toolName = "create_booking",
                arguments = bookingArguments(hotel, price),
                principal = traveller.principal,
                tenant = tenant,
                domainVersion = "quote-7@1",
                expiresAt = at("12:00"),
            )
        }

    @Test
    fun `P1-02 a completed approval step is not replayed to a caller with another binding`() = runTest {
        val alice = Traveller("alice", "bearer-1")
        val carol = Traveller("carol", "bearer-3")
        desk.mayBook["carol"] = true
        val pending = assertIs<ApprovalCall.Waiting>(book(alice, "acme", "hotel-1", 240))
        store.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "admin")
        val aliceResult = assertIs<ApprovalCall.Done>(book(alice, "acme", "hotel-1", 240)).result
        assertEquals(ToolCallOutcome.Completed, aliceResult.outcome)

        val asCarol = runCatching { book(carol, "globex", "hotel-9", 999) }

        val replayed = asCarol.getOrNull()
        assertFalse(
            replayed is ApprovalCall.Done && replayed.result.outcome == ToolCallOutcome.Completed &&
                replayed.result.text == aliceResult.text,
            "carol (tenant globex, other arguments) received alice's recorded result: " +
                "${(replayed as? ApprovalCall.Done)?.result?.text}",
        )
        assertEquals(1, desk.bookings.get())
    }

    private companion object {
        const val RUN = "booking-p1-02"
    }
}
