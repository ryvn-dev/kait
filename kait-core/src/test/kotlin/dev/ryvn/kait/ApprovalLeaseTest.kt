@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ApprovalLeaseTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bookings = AtomicInteger()

    private fun agent(): Agent<String> = createAgent<String> {
        model = FakeModel.ofSteps()
        timeout = 2.minutes
        tools {
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
            ) { request, _, _ ->
                bookings.incrementAndGet()
                "booked ${request.hotel}"
            }
        }
    }

    private suspend fun book(on: ExecutionStore, lease: Duration? = null): ApprovalCall = agent().runScope(on, RUN, "alice") {
        callAfterApproval(
            id = BOOK.id, version = BOOK.version, toolName = "create_booking",
            arguments = bookingArguments("hotel-1", 240),
            principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
            lease = lease,
        )
    }

    /** A store through which process A pauses right after it recorded Executing, before its handler is called. */
    private class PausedAfterStart(private val store: ExecutionStore) : ExecutionStore by store {
        val written = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            val version = store.startStep(runId, step, intent, expectedVersion)
            written.complete(Unit)
            resume.await()
            return version
        }
    }

    private suspend fun approved() {
        val pending = assertIs<ApprovalCall.Waiting>(book(store))
        store.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "manager-bob")
    }

    private suspend fun started(): StepRecord.Started = assertIs<StepRecord.Started>(store.loadRun(RUN)!!.stepRecord(BOOK))

    @Test
    fun `a resumer while the first process holds the lease gets StepRunning and the tool runs once`() = runBlocking {
        withTimeout(30.seconds) {
            approved()
            val a = PausedAfterStart(store)
            val first = async { book(a) }
            a.written.await()
            val intent = started().intent!!.jsonObject
            val leaseUntil = Instant.parse(intent.getValue("leaseUntil").jsonPrimitive.content)
            assertEquals(at("11:02").plusSeconds(30), leaseUntil)
            clock.set(at("11:02"))

            val running = assertFailsWith<ExecutionConflictException> { book(store) }

            assertEquals(ExecutionConflictReason.StepRunning, running.reason)
            assertEquals(intent, started().intent)
            assertEquals(0, bookings.get())
            a.resume.complete(Unit)
            val done = assertIs<ApprovalCall.Done>(first.await())
            assertEquals(ToolCallOutcome.Completed, done.result.outcome)
            assertEquals(1, bookings.get())
            assertIs<StepRecord.Completed>(store.loadRun(RUN)!!.stepRecord(BOOK))
            assertEquals("booked hotel-1", assertIs<ApprovalCall.Done>(book(store)).result.text)
            assertEquals(1, bookings.get())
        }
    }

    @Test
    fun `after the lease ended a resumer sees an unknown outcome and the first process does not run the tool`(): Unit = runBlocking {
        withTimeout(30.seconds) {
            approved()
            val a = PausedAfterStart(store)
            val first = async { runCatching { book(a) } }
            a.written.await()
            clock.set(at("11:02").plusSeconds(30))

            val unknown = assertFailsWith<ExecutionConflictException> { book(store) }

            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
            a.resume.complete(Unit)
            val owner = assertIs<ExecutionConflictException>(first.await().exceptionOrNull())
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, owner.reason)
            assertEquals(0, bookings.get())
            started()
        }
    }

    @Test
    fun `an explicit lease replaces the one taken from the run timeout`() = runBlocking {
        withTimeout(30.seconds) {
            approved()
            val a = PausedAfterStart(store)
            val first = async { book(a, lease = 10.minutes) }
            a.written.await()
            clock.set(at("11:09"))

            val running = assertFailsWith<ExecutionConflictException> { book(store) }

            assertEquals(ExecutionConflictReason.StepRunning, running.reason)
            a.resume.complete(Unit)
            assertIs<ApprovalCall.Done>(first.await())
            assertEquals(1, bookings.get())
        }
    }

    @Test
    fun `a step started without a lease, as 0_1_0-alpha_1 recorded it, is an unknown outcome at once`() = runBlocking {
        approved()
        val created = store.loadRun(RUN)!!.run.version
        store.startStep(
            RUN, BOOK,
            kotlinx.serialization.json.buildJsonObject {
                put("v", kotlinx.serialization.json.JsonPrimitive(1))
                put("idempotencyKey", kotlinx.serialization.json.JsonPrimitive("$RUN:book@1"))
            },
            created,
        )

        val unknown = assertFailsWith<ExecutionConflictException> { book(store) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(0, bookings.get())
    }

    @Test
    fun `a lease that is not positive is refused before anything is written`() = runBlocking {
        approved()
        val before = store.loadRun(RUN)

        assertFailsWith<IllegalArgumentException> { book(store, lease = Duration.ZERO) }

        assertEquals(before, store.loadRun(RUN))
    }

    private companion object {
        const val RUN = "booking-lease"
    }
}
