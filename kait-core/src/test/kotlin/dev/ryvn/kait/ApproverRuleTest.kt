@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class ApproverRuleTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bookings = mutableListOf<String>()
    private val asked = mutableListOf<Pair<String, String>>()

    /** Nobody approves their own call, and only managers approve. */
    private val notTheRequester: suspend (ApprovalRecord, String) -> Boolean = { approval, decider ->
        asked += approval.approvalId to decider
        decider != approval.binding.principal && decider.startsWith("manager-")
    }

    private fun agent(hooks: MiddlewareBuilder<String>.() -> Unit = {}): Agent<String> = createAgent<String> {
        model = FakeModel.ofSteps()
        middleware(hooks)
        tools {
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
            ) { request, _, key ->
                bookings += key
                "booked ${request.hotel}"
            }
        }
    }

    private suspend fun book(
        approvers: (suspend (ApprovalRecord, String) -> Boolean)? = notTheRequester,
        agent: Agent<String> = agent(),
    ): ApprovalCall =
        agent.runScope(store, RUN, "alice") {
            callAfterApproval(
                id = BOOK.id, version = BOOK.version, toolName = "create_booking",
                arguments = bookingArguments("hotel-1", 240),
                principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
                approvers = approvers,
            )
        }

    @Test
    fun `a decider the rule refuses gets a conflict and the approval stays pending`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval

        val refused = assertFailsWith<ExecutionConflictException> {
            store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "alice", approvers = notTheRequester)
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(RunOutcome.Rejected, refused.outcome)
        assertEquals(pending.approvalId, refused.approvalId)
        assertEquals(ApprovalState.Pending, store.loadApproval(RUN, pending.approvalId)!!.state)
        assertEquals(listOf(pending.approvalId to "alice"), asked)
        val decided = store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob", approvers = notTheRequester)
        assertEquals(ApprovalState.Approved, decided!!.state)
        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(book()).result.outcome)
        assertEquals(1, bookings.size)
    }

    @Test
    fun `an approval decided by someone the rule refuses is not used and a new one is requested`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "alice")

        val again = assertIs<ApprovalCall.Waiting>(book())

        assertNotEquals(pending.approvalId, again.approval.approvalId)
        assertEquals(ApprovalState.Pending, again.approval.state)
        assertEquals(0, bookings.size)
        store.decideApproval(RUN, again.approval.approvalId, approved = true, decidedBy = "manager-bob", approvers = notTheRequester)
        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(book()).result.outcome)
        assertEquals(1, bookings.size)
    }

    @Test
    fun `a denial stays final whoever decided it`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "alice")

        val denied = assertIs<ApprovalCall.Done>(book())

        assertEquals(ToolCallOutcome.Rejected, denied.result.outcome)
        assertEquals(0, bookings.size)
    }

    @Test
    fun `without a rule anyone but the requester may approve`() = runTest {
        val pending = assertIs<ApprovalCall.Waiting>(book(approvers = null)).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "alice")
        val again = assertIs<ApprovalCall.Waiting>(book(approvers = null)).approval
        store.decideApproval(RUN, again.approvalId, approved = true, decidedBy = "bob")

        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(book(approvers = null)).result.outcome)
        assertEquals(1, bookings.size)
    }

    @Test
    fun `an unknown approval is null and asks the rule nothing`() = runTest {
        assertEquals(null, store.decideApproval(RUN, "missing", approved = true, decidedBy = "manager-bob", approvers = notTheRequester))
        assertEquals(emptyList(), asked)
    }

    /** Books with an approval that expires while the rule is asked for the [slow]th time in this pass. */
    private suspend fun bookWithARuleSlowAt(slow: Int): Result<ApprovalCall> {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        var times = 0
        val rule: suspend (ApprovalRecord, String) -> Boolean = { _, _ ->
            if (++times == slow) clock.set(at("12:30"))
            true
        }
        return runCatching { book(rule) }.also { assertEquals(slow, times, "$it") }
    }

    @Test
    fun `an approval that expires while the rule is asked lets nothing run`() = runTest {
        val refused = bookWithARuleSlowAt(1)

        assertEquals(0, bookings.size, "$refused")
        assertEquals(emptyList(), store.loadRun(RUN)!!.steps, "$refused")
    }

    @Test
    fun `an approval that expires while the rule is asked at the handler is refused as expired`() = runTest {
        val refused = assertIs<ExecutionConflictException>(bookWithARuleSlowAt(2).exceptionOrNull())

        assertEquals(ExecutionConflictReason.ApprovalExpired, refused.reason)
        assertEquals(0, bookings.size)
    }

    private companion object {
        const val RUN = "booking-approver-rule"
    }

    @Test
    fun `an approver whose authority ends while middleware runs no longer counts at the handler`() = runTest {
        var mayApprove = true
        val rule: suspend (ApprovalRecord, String) -> Boolean = { _, decidedBy -> decidedBy == "manager-bob" && mayApprove }
        val revoking = agent {
            wrapToolCall { request, handler ->
                mayApprove = false
                handler(request)
            }
        }
        val pending = assertIs<ApprovalCall.Waiting>(book(rule)).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")

        val refused = assertFailsWith<ExecutionConflictException> { book(rule, revoking) }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(0, bookings.size, "the tool ran on the approval of a person the rule no longer accepts")
    }
}
