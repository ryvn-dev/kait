@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The execution store's time on the test's virtual clock, so a lease ends when the test's time passes it. */
internal class VirtualStoreClock(private val scheduler: TestCoroutineScheduler, private val start: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = start.plusMillis(scheduler.currentTime)
}

/**
 * A booking service whose booking takes [takes] of virtual time and then, with [breaks], drops the connection; it counts starts
 * and bookings that landed.
 */
internal class SlowBookings(
    private val scheduler: TestCoroutineScheduler,
    private val takes: Duration,
    private val breaks: Boolean = false,
) {
    val started = AtomicInteger()
    val landed = AtomicInteger()

    @Volatile
    var cancelledAt: Long? = null

    suspend fun book(hotel: String): String {
        started.incrementAndGet()
        try {
            delay(takes)
        } catch (e: CancellationException) {
            cancelledAt = scheduler.currentTime
            throw e
        }
        if (breaks) throw IOException("connection reset")
        landed.incrementAndGet()
        return "booked $hotel"
    }
}

class LeaseDeadlineTest {
    private val turnStep = StepKey("tool-call:0:0", 0)

    private fun scopeAgent(bookings: SlowBookings): Agent<String> = createAgent<String> {
        model = FakeModel.ofSteps()
        timeout = 10.minutes
        tools {
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
            ) { request, _, _ -> bookings.book(request.hotel) }
        }
    }

    private suspend fun callBooking(bookings: SlowBookings, store: ExecutionStore, lease: Duration): ApprovalCall =
        scopeAgent(bookings).runScope(store, RUN, "alice") {
            callAfterApproval(
                id = BOOK.id, version = BOOK.version, toolName = "create_booking",
                arguments = bookingArguments("hotel-1", 240),
                principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
                lease = lease,
            )
        }

    private fun turnAgent(
        model: ChatModel,
        store: ExecutionStore,
        bookings: SlowBookings,
        lease: Duration? = 1.minutes,
        runTimeout: Duration? = 10.minutes,
        needsPerson: Boolean = true,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
    ): Agent<Customer> = createAgent<Customer> {
        this.model = model
        executionStore = store
        timeout = runTimeout
        tools {
            val book: suspend (BookingRequest, Customer, String) -> String = { request, _, _ -> bookings.book(request.hotel) }
            if (needsPerson) {
                writeTool<BookingRequest>(
                    "create_booking",
                    "Book a hotel at the quoted price",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { request, _ -> "quote@${request.price}" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                        lease = lease,
                    ),
                    retry = retry,
                    handler = book,
                )
            } else {
                writeTool<BookingRequest>(
                    "create_booking",
                    "Book a hotel at the quoted price",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}" },
                    handler = book,
                )
            }
        }
    }

    /** Books once, then answers after [answer] completes, so a second resumer can look at the run in between. */
    private fun bookingModel(answer: CompletableDeferred<Unit>? = null): FakeModel = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
            calls(book("c1"))
        } else {
            answer?.await()
            ModelResponse(Message.Assistant("done"))
        }
    }

    private suspend fun pausedAndApproved(
        store: ExecutionStore,
        bookings: SlowBookings,
        model: ChatModel,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
    ) {
        val paused = assertIs<Turn.AwaitingApproval>(
            turnAgent(model, store, bookings, retry = retry).start("Book it", context = Customer("alice"), runId = "r1", owner = aliceOwner),
        )
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
    }

    @Test
    fun `an approval call's handler still running at its lease end is cancelled there and its outcome is unknown`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("11:00")))
        val bookings = SlowBookings(testScheduler, takes = 5.minutes)
        val pending = assertIs<ApprovalCall.Waiting>(callBooking(bookings, store, 1.minutes))
        store.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val startedAt = testScheduler.currentTime

        val owner = async { callBooking(bookings, store, 1.minutes) }
        testScheduler.advanceTimeBy(61.seconds)
        val second = assertFailsWith<ExecutionConflictException> { callBooking(bookings, store, 1.minutes) }

        assertEquals(startedAt + 60_000, bookings.cancelledAt)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, second.reason)
        val open = assertIs<ApprovalCall.Unknown>(owner.await())
        assertEquals(BOOK to "book:hotel-1", open.step to open.unknown.key)
        assertEquals(UnknownWhy.NoCheck, open.unknown.why, "the worker that started it says so itself, so nobody is at it")
        assertEquals(at("11:01"), open.unknown.leaseUntil)
        assertEquals(open.unknown, second.unknown, "whoever calls it next reads the same")
        assertEquals(1, bookings.started.get())
        assertEquals(0, bookings.landed.get())
        assertIs<StepRecord.Started>(store.loadRun(RUN)!!.stepRecord(BOOK))
    }

    @Test
    fun `a turn's approved write still running at its lease end is cancelled there and its outcome is unknown`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val bookings = SlowBookings(testScheduler, takes = 5.minutes)
        val answer = CompletableDeferred<Unit>()
        val model = bookingModel(answer)
        pausedAndApproved(store, bookings, model)
        val startedAt = testScheduler.currentTime

        val owner = async {
            assertFailsWith<ExecutionConflictException> { turnAgent(model, store, bookings).resume("r1", Customer("alice"), aliceOwner) }
        }
        testScheduler.advanceTimeBy(61.seconds)
        val second = assertFailsWith<ExecutionConflictException> {
            turnAgent(model, store, bookings).resume("r1", Customer("alice"), aliceOwner)
        }

        assertEquals(startedAt + 60_000, bookings.cancelledAt)
        assertEquals(ExecutionConflictReason.StepRunning, second.reason, "the owner's turn is still at work")
        assertNull(second.step)
        answer.complete(Unit)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, owner.await().reason)
        val later = assertFailsWith<ExecutionConflictException> {
            turnAgent(model, store, bookings).resume("r1", Customer("alice"), aliceOwner)
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, later.reason)
        val output = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertEquals(TOLD_UNKNOWN, output.text)
        assertEquals(1, bookings.started.get())
        assertEquals(0, bookings.landed.get())
        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep))
    }

    @Test
    fun `a turn's plain write still running at the default lease end of an agent without a run timeout is cancelled there`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val bookings = SlowBookings(testScheduler, takes = 20.minutes)
        val startedAt = testScheduler.currentTime

        val model = bookingModel()

        val open = assertFailsWith<ExecutionConflictException> {
            turnAgent(model, store, bookings, runTimeout = null, needsPerson = false)
                .start("Book it", context = Customer("alice"), runId = "r1", owner = aliceOwner)
        }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
        assertEquals(startedAt + 10.minutes.inWholeMilliseconds + 30_000, bookings.cancelledAt)
        val output = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(TOLD_UNKNOWN, output.text)
        assertEquals(1, bookings.started.get())
        assertEquals(0, bookings.landed.get())
        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep))
    }

    @Test
    fun `a handler that finishes inside its lease is not cancelled and its result is recorded`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val bookings = SlowBookings(testScheduler, takes = 59.seconds)
        val model = bookingModel()
        pausedAndApproved(store, bookings, model)

        val done = assertIs<Turn.Completed>(turnAgent(model, store, bookings).resume("r1", Customer("alice"), aliceOwner))

        assertNull(bookings.cancelledAt)
        assertEquals("booked hotel-1", done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertEquals(1, bookings.landed.get())
        assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(turnStep))

        val scopeStore = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("11:00")))
        val pending = assertIs<ApprovalCall.Waiting>(callBooking(bookings, scopeStore, 1.minutes))
        scopeStore.decideApproval(RUN, pending.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val called = assertIs<ApprovalCall.Done>(callBooking(bookings, scopeStore, 1.minutes))

        assertEquals(ToolCallOutcome.Completed, called.result.outcome)
        assertNull(bookings.cancelledAt)
        assertEquals(2, bookings.landed.get())
        assertIs<StepRecord.Completed>(scopeStore.loadRun(RUN)!!.stepRecord(BOOK))
    }

    @Test
    fun `an approved write starts no attempt whose wait ends after its lease, and is unknown when the lease ends`() = runTest {
        for ((takes, attempts) in listOf(50.seconds to 1, 20.seconds to 2)) {
            val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
            val bookings = SlowBookings(testScheduler, takes, breaks = true)
            val retry = ToolRetryPolicy.Transient(maxAttempts = 5, initialBackoff = 30.seconds)
            val model = bookingModel()
            pausedAndApproved(store, bookings, model, retry)
            val startedAt = testScheduler.currentTime

            val open = assertFailsWith<ExecutionConflictException>("$takes") {
                turnAgent(model, store, bookings, retry = retry).resume("r1", Customer("alice"), aliceOwner)
            }

            assertEquals(startedAt + 60_000, testScheduler.currentTime, "$takes: the lease did not end the call")
            assertEquals(attempts, bookings.started.get(), "$takes")
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason, "$takes")
            assertEquals(TOLD_UNKNOWN, model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text, "$takes")
            assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep), "$takes")
            val waits = store.runRecord("r1").getValue("events").jsonArray
                .count { it.jsonObject.getValue("kind").jsonPrimitive.content == "retry.scheduled" }
            assertTrue(waits >= 1, "$takes: no retry was waited for")
        }
    }

    private companion object {
        const val RUN = "booking-deadline"
    }
}
