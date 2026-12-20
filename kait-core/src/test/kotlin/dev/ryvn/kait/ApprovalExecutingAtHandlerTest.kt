@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class ApprovalExecutingAtHandlerTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bookings = mutableListOf<String>()

    private fun agent(middleware: MiddlewareBuilder<String>.() -> Unit = {}): Agent<String> = createAgent<String> {
        model = dev.ryvn.kait.test.FakeModel.ofSteps()
        clock = this@ApprovalExecutingAtHandlerTest.clock
        tools {
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { request, _, key ->
                bookings += key
                "booked ${request.hotel}"
            }
        }
        middleware(middleware)
    }

    private suspend fun book(agent: Agent<String>): ApprovalCall = agent.runScope(store, RUN, "alice") {
        callAfterApproval(
            id = BOOK.id, version = BOOK.version, toolName = "create_booking",
            arguments = bookingArguments("hotel-1", 240),
            principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
        )
    }

    private suspend fun approved() {
        val pending = assertIs<ApprovalCall.Waiting>(book(agent()))
        store.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "manager-bob")
    }

    @Test
    fun `a middleware answer for an approved call is not stored and leaves the approval usable`() = runTest {
        approved()

        val answered = book(agent { wrapToolCall { request, _ -> ToolResult(request.call.id, "served from cache") } })

        assertEquals("served from cache", assertIs<ApprovalCall.Done>(answered).result.text)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK), "a substituted answer was recorded for a tool that never ran")
        assertEquals(RunStatus.Waiting, store.loadRun(RUN)!!.run.status)
        val booked = assertIs<ApprovalCall.Done>(book(agent()))
        assertEquals(ToolCallOutcome.Completed, booked.result.outcome)
        assertEquals(1, bookings.size)
        assertIs<StepRecord.Completed>(store.loadRun(RUN)!!.stepRecord(BOOK))
    }

    @Test
    fun `a middleware that throws before the handler records no start and leaves the approval usable`() = runTest {
        approved()

        assertFailsWith<IllegalStateException> {
            book(agent { wrapToolCall { _, _ -> throw IllegalStateException("rate limiter down") } })
        }

        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK), "a throw before the handler left the step started")
        val booked = assertIs<ApprovalCall.Done>(book(agent()))
        assertEquals(ToolCallOutcome.Completed, booked.result.outcome)
        assertEquals(1, bookings.size)
    }

    @Test
    fun `the step is started when the handler is called, after every middleware`() = runTest {
        approved()
        val seen = mutableListOf<StepRecord?>()

        val booked = book(
            agent {
                wrapToolCall { request, handler ->
                    seen += store.loadRun(RUN)!!.stepRecord(BOOK)
                    handler(request)
                }
            },
        )

        assertEquals(listOf<StepRecord?>(null), seen)
        assertEquals(ToolCallOutcome.Completed, assertIs<ApprovalCall.Done>(booked).result.outcome)
        assertIs<StepRecord.Completed>(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(1, bookings.size)
    }

    @Test
    fun `an approval that expires while middleware runs is not used and the tool does not run`() = runTest {
        approved()

        val expired = assertFailsWith<ExecutionConflictException> {
            book(
                agent {
                    wrapToolCall { request, handler ->
                        clock.set(at("12:00"))
                        handler(request)
                    }
                },
            )
        }

        assertEquals(ExecutionConflictReason.ApprovalExpired, expired.reason)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(0, bookings.size)
    }

    private companion object {
        const val RUN = "booking-at-handler"
    }
}
