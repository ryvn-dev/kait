@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DurableReconcileTest {
    private val agent = createAgent { model = FakeModel.scripted() }
    private val request = RoomRequest(hotel = "harbour", room = "12", night = "2027-03-01")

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
    fun `a booking reconciled as made resumes with the recorded confirmation`() = runTest {
        val store = InMemoryExecutionStore()
        crashMidBooking(store)

        reconcileBooking(store) { BookingConfirmation("H-42") }

        val resumed = bookOnce(agent, store, request) { error("a recorded booking must not be made again") }
        assertEquals(BookingConfirmation("H-42"), resumed)
    }

    @Test
    fun `a booking reconciled as not made resumes with the recorded failure`() = runTest {
        val store = InMemoryExecutionStore()
        crashMidBooking(store)

        reconcileBooking(store) { null }

        val failed = assertFailsWith<DurableStepFailedException> {
            bookOnce(agent, store, request) { error("a failed booking must not be made again") }
        }
        assertEquals("KAIT-E127", failed.code)
        assertEquals("the hotel has no booking for this request", failed.recordedMessage)
    }
}
