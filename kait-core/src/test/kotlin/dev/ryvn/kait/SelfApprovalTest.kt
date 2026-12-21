@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** Without an approver rule, the person a run-scope call is for cannot approve it; anyone else can. */
class SelfApprovalTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bookings = mutableListOf<String>()

    private val agent: Agent<String> = createAgent<String> {
        model = FakeModel.ofSteps()
        tools {
            writeTool<BookingRequest>("create_booking", "Book a hotel", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { request, _, key ->
                bookings += key
                "booked ${request.hotel}"
            }
        }
    }

    private suspend fun book(
        withRule: Boolean = false,
        approvers: (suspend (ApprovalRecord, String) -> Boolean)? = null,
        on: ExecutionStore = store,
    ): ApprovalCall =
        agent.runScope(on, RUN, "alice") {
            if (withRule) {
                callAfterApproval(
                    id = BOOK.id, version = BOOK.version, toolName = "create_booking", arguments = bookingArguments("hotel-1", 240),
                    principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"), approvers = approvers,
                )
            } else {
                callAfterApproval(
                    id = BOOK.id, version = BOOK.version, toolName = "create_booking", arguments = bookingArguments("hotel-1", 240),
                    principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
                )
            }
        }

    @Test
    fun `an approval the requester gave is not used, on either overload, and a new one is requested`() = runTest {
        for (withRule in listOf(false, true)) {
            val on = InMemoryExecutionStore(clock = clock)
            val pending = assertIs<ApprovalCall.Waiting>(book(withRule, on = on)).approval
            on.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "alice")

            val again = assertIs<ApprovalCall.Waiting>(book(withRule, on = on))

            assertNotEquals(pending.approvalId, again.approval.approvalId)
            assertEquals(ApprovalState.Pending, again.approval.state)
            assertEquals(0, bookings.size)
        }
    }

    @Test
    fun `another person's approval runs the call once`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")

        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(book()).result.outcome)
        assertEquals(1, bookings.size)
    }

    @Test
    fun `the requester may still deny their own call`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "alice")

        assertEquals(ToolCallOutcome.Rejected, assertIs<ApprovalCall.Done>(book()).result.outcome)
        assertEquals(0, bookings.size)
    }

    @Test
    fun `a rule that accepts anyone lets the requester approve`() = runTest {
        val anyone: suspend (ApprovalRecord, String) -> Boolean = { _, _ -> true }
        val pending = assertIs<ApprovalCall.Waiting>(book(withRule = true, approvers = anyone)).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "alice")

        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(book(withRule = true, approvers = anyone)).result.outcome)
        assertEquals(1, bookings.size)
    }

    private companion object {
        const val RUN = "booking-self-approval"
    }
}
