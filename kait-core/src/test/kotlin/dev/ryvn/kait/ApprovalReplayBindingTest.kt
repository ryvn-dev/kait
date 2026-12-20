@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ApprovalReplayBindingTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = BookingDesk()
    private val alice = Traveller("alice", "bearer-1")

    private suspend fun book(on: ExecutionStore = store, tenant: String = "acme", domainVersion: String = "quote-7@1"): ApprovalCall =
        desk.agent(FakeModel.ofSteps(), clock).runScope(on, RUN, alice) {
            callAfterApproval(
                id = BOOK.id, version = BOOK.version, toolName = "create_booking",
                arguments = bookingArguments("hotel-1", 240),
                principal = alice.principal, tenant = tenant, domainVersion = domainVersion, expiresAt = at("12:00"),
            )
        }

    private suspend fun approved(): String {
        val pending = assertIs<ApprovalCall.Waiting>(book()).approval
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        return pending.approvalId
    }

    @Test
    fun `a completed step is replayed under its own binding and refused under another tenant or domain version`() = runTest {
        val approvalId = approved()
        val booked = assertIs<ApprovalCall.Done>(book()).result

        for ((tenant, domainVersion) in listOf("globex" to "quote-7@1", "acme" to "quote-7@2")) {
            val refused = assertFailsWith<ExecutionConflictException> { book(tenant = tenant, domainVersion = domainVersion) }
            assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
            assertEquals(RunOutcome.Rejected, refused.outcome)
            assertEquals(approvalId, refused.approvalId)
            assertEquals(BOOK, refused.step)
        }
        assertEquals(booked.text, assertIs<ApprovalCall.Done>(book()).result.text)
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `a started step of another binding is refused before its unknown outcome is reported`() = runTest {
        approved()
        val crashing = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                throw IllegalStateException("process stopped")
        }
        assertFailsWith<IllegalStateException> { book(on = crashing) }
        clock.set(at("11:03"))

        val other = assertFailsWith<ExecutionConflictException> { book(tenant = "globex") }
        val own = assertFailsWith<ExecutionConflictException> { book() }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, other.reason)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, own.reason)
        assertEquals(1, desk.bookings.get())
    }

    private companion object {
        const val RUN = "booking-replay-binding"
    }
}
