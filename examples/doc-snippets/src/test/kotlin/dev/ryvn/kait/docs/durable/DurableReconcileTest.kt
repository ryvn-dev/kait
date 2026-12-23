@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DurableReconcileTest {
    private val agent = createAgent { model = FakeModel.scripted() }
    private val request = RoomRequest(hotel = "harbour", room = "12", night = "2027-03-01")
    private val clock = MovableClock(Instant.parse("2027-03-01T09:00:00Z"))
    private val store = InMemoryExecutionStore(clock = clock)

    private class MovableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private suspend fun TestScope.crashMidBooking(store: ExecutionStore) {
        val entered = CompletableDeferred<Unit>()
        val first = launch {
            bookOnce(agent, store, request) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        first.cancelAndJoin()
        val unknown = assertFailsWith<ExecutionConflictException> {
            bookOnce(agent, store, request) { error("an unknown booking must not be made again") }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
    }

    @Test
    fun `a booking whose first answer was lost is asked for again under the same key`() = runTest {
        val keys = mutableListOf<String>()

        val confirmation = bookWithRetry(agent, store, request) { key ->
            keys += key
            if (keys.size == 1) throw IOException("connection reset")
            BookingConfirmation("H-42")
        }

        assertEquals(BookingConfirmation("H-42"), confirmation)
        assertEquals(listOf("booking-42", "booking-42"), keys)
    }

    @Test
    fun `a step younger than the longest step is left for its owner`() = runTest {
        crashMidBooking(store)
        clock.now = clock.now.plus(Duration.ofMinutes(15))

        reconcileBooking(store, clock) { error("the hotel must not be asked while the owner may be running") }

        val unknown = assertFailsWith<ExecutionConflictException> {
            bookOnce(agent, store, request) { error("an unknown booking must not be made again") }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
    }

    @Test
    fun `a booking reconciled as made resumes with the recorded confirmation`() = runTest {
        crashMidBooking(store)
        clock.now = clock.now.plus(Duration.ofMinutes(16))

        reconcileBooking(store, clock) { BookingConfirmation("H-42") }

        val resumed = bookOnce(agent, store, request) { error("a recorded booking must not be made again") }
        assertEquals(BookingConfirmation("H-42"), resumed)
    }

    @Test
    fun `a booking reconciled as not made resumes with the recorded failure`() = runTest {
        crashMidBooking(store)
        clock.now = clock.now.plus(Duration.ofMinutes(16))

        reconcileBooking(store, clock) { null }

        val failed = assertFailsWith<DurableStepFailedException> {
            bookOnce(agent, store, request) { error("a failed booking must not be made again") }
        }
        assertEquals("KAIT-E127", failed.code)
        assertEquals("the hotel has no booking for this request", failed.recordedMessage)
    }

    @Test
    fun `a letter drafted before the process stopped is sent as it was drafted, without asking the model again`() = runTest {
        val model = FakeModel.scripted("Dear Ann", "Dear Bob")
        val writer = createAgent { this.model = model }
        val stops = FaultyStore(store).apply { stopAt(StorePoint.StepStart) }
        assertFailsWith<ProcessStopped> { sendLetter(writer, stops) { _, _ -> error("the process stopped before the letter was sent") } }

        assertEquals("sent Dear Ann", sendLetter(writer, store) { _, text -> "sent $text" })
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a draft a crash interrupted runs again under a raised version once the old one is recorded failed`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val first = launch {
            draftOnce(agent, store) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        first.cancelAndJoin()
        val refused = assertFailsWith<ExecutionConflictException> { store.finishRun("report-7") }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refused.reason)

        assertEquals("a second draft", draftAgain(agent, store) { "a second draft" })

        store.finishRun("report-7")
        assertEquals(RunStatus.Finished, store.loadRun("report-7")?.run?.status)
    }
}
