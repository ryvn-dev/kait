@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class Booking(val hotel: String)

class ToolTimeoutUnderLeaseTest {
    @Test
    fun `a tool timeout shorter than the lease ends the write first, with the timeout's unknown outcome`() = runTest {
        val start = Instant.parse("2026-01-05T10:00:00Z")
        val scheduler = testScheduler
        val store = InMemoryExecutionStore(
            clock = object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this

                override fun instant(): Instant = start.plusMillis(scheduler.currentTime)
            },
        )
        var cancelledAt: Long? = null
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("c1", "book", buildJsonObject { put("hotel", "hotel-1") }))),
                    finishReason = FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("done"))
            }
        }
        val agent = createAgent<String> {
            this.model = model
            executionStore = store
            timeout = 10.minutes
            middleware { use(toolTimeoutMiddleware(10.seconds)) }
            tools {
                writeTool<Booking>(
                    "book",
                    "Book a hotel",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, user -> user },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "v1" },
                        approvers = { _, _ -> true },
                        expiresIn = 30.minutes,
                        lease = 1.minutes,
                    ),
                ) { booking, _, _ ->
                    try {
                        delay(5.minutes)
                    } catch (e: CancellationException) {
                        cancelledAt = scheduler.currentTime
                        throw e
                    }
                    "booked ${booking.hotel}"
                }
            }
        }
        val owner = TurnOwner("alice", "acme")
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book it", context = "alice", runId = "r1", owner = owner))
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager")
        val startedAt = testScheduler.currentTime

        val open = assertFailsWith<ExecutionConflictException> { agent.resume("r1", "alice", owner) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
        assertEquals(startedAt + 10_000, cancelledAt)
        val output = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue(output.text.startsWith("Error: It is not known whether this was done: it may have taken effect, or it may not."), output.text)
        assertEquals("book:hotel-1", open.unknown?.key)
        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(StepKey("tool-call:0:0", 0)))
    }
}
