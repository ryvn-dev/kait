@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class FinishBooking(val hotel: String)

/** What finishRun saves, what it refuses, and how it meets other writers of the run. */
class FinishRunTest {
    private val store = InMemoryExecutionStore()
    private val agent = createAgent { model = FakeModel.scripted("unused") }
    private val pay = StepKey("pay", 1)

    private suspend fun paid(store: ExecutionStore = this.store, runId: String = "order-7") =
        agent.runScope(store, runId) { durableStep<String>("pay", 1, boundTo = "order-7") { "paid" } }

    /** Another writer changes the run just before each of the first [rivals] saves that would finish it. */
    private class BusyStore(
        private val delegate: ExecutionStore,
        rivals: Int,
        private val rival: RunStatus,
    ) : ExecutionStore by delegate {
        private val left = AtomicInteger(rivals)
        val finishing = AtomicInteger()

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            if (status == RunStatus.Finished) {
                finishing.incrementAndGet()
                if (left.getAndDecrement() > 0) {
                    delegate.saveRun(runId, rival, state, delegate.loadRun(runId)!!.run.version)
                }
            }
            return delegate.saveRun(runId, status, state, expectedVersion)
        }
    }

    @Test
    fun `a finished run is no longer listed, keeps its state and steps, and finishing it again changes nothing`() = runTest {
        val state = buildJsonObject { put("cart", "kept") }
        store.saveRun("order-7", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        paid()

        store.finishRun("order-7")

        val finished = store.loadRun("order-7")!!
        assertEquals(RunStatus.Finished, finished.run.status)
        assertEquals(state, finished.run.state)
        assertIs<StepRecord.Completed>(finished.stepRecord(pay))
        assertEquals(emptyList(), store.listResumableRuns(10))
        store.finishRun("order-7")
        assertEquals(finished.run.version, store.loadRun("order-7")!!.run.version)
    }

    @Test
    fun `a run the store does not hold is RunNotFound`() = runTest {
        assertEquals(
            ExecutionConflictReason.RunNotFound,
            assertFailsWith<ExecutionConflictException> { store.finishRun("order-8") }.reason,
        )
    }

    @Test
    fun `a run with a started step is refused, naming the step, unless the caller gives it up`() = runTest {
        runCatching {
            agent.runScope(store, "order-7") {
                durableStep<String>("pay", 1, boundTo = "order-7") { throw IOException("reset") }
            }
        }

        val open = assertFailsWith<ExecutionConflictException> { store.finishRun("order-7") }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
        assertEquals(pay, open.step)
        assertEquals(RunStatus.Running, store.loadRun("order-7")!!.run.status)
        store.finishRun("order-7", evenWithStartedSteps = true)
        assertEquals(RunStatus.Finished, store.loadRun("order-7")!!.run.status)
        assertIs<StepRecord.Started>(store.loadRun("order-7")!!.stepRecord(pay))
    }

    @Test
    fun `a run another writer changes meanwhile is read again and finished`() = runTest {
        paid()
        val busy = BusyStore(store, rivals = 4, rival = RunStatus.Running)

        busy.finishRun("order-7")

        assertEquals(5, busy.finishing.get())
        assertEquals(RunStatus.Finished, store.loadRun("order-7")!!.run.status)
    }

    @Test
    fun `a run that keeps changing is a conflict after five tries`() = runTest {
        paid()
        val busy = BusyStore(store, rivals = 100, rival = RunStatus.Running)

        val stale = assertFailsWith<ExecutionConflictException> { busy.finishRun("order-7") }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals(5, busy.finishing.get())
        assertEquals(RunStatus.Running, store.loadRun("order-7")!!.run.status)
    }

    @Test
    fun `a run another writer finishes meanwhile is finished`() = runTest {
        paid()
        val busy = BusyStore(store, rivals = 1, rival = RunStatus.Finished)

        busy.finishRun("order-7")

        assertEquals(1, busy.finishing.get())
        assertEquals(RunStatus.Finished, store.loadRun("order-7")!!.run.status)
    }

    @Test
    fun `a leased run is finished under the caller's lease or under one of its own, and refused while another worker holds it`() = runTest {
        for (run in listOf("order-7", "order-8")) store.withRunLease(run) { paid(runId = run) }
        val held = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val worker = async { store.withRunLease("order-7") { held.complete(Unit); leave.await() } }
        held.await()

        val refused = assertFailsWith<ExecutionConflictException> { store.finishRun("order-7") }

        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertNotNull(refused.leaseUntil)
        assertEquals(RunStatus.Running, store.loadRun("order-7")!!.run.status)
        leave.complete(Unit)
        worker.await()
        repeat(2) { store.finishRun("order-7") }
        store.withRunLease("order-8") { store.finishRun("order-8") }
        for (run in listOf("order-7", "order-8")) assertEquals(RunStatus.Finished, store.loadRun(run)!!.run.status)
    }

    @Test
    fun `a paused turn loses its history and can no longer be resumed`() = runTest {
        val owner = TurnOwner("sam", "acme")
        val bookings = AtomicInteger()
        val travel = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand") }))
            executionStore = store
            tools {
                writeTool<FinishBooking>(
                    "book_hotel", "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, _ -> owner.principal },
                        tenant = { _, _ -> owner.tenant },
                        domainVersion = { _, _ -> "rates@1" },
                        approvers = { _, by -> by.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                ) { _, _, _ -> "booked ${bookings.incrementAndGet()}" }
            }
        }
        val paused = assertIs<Turn.AwaitingApproval>(travel.start("Book the Grand", runId = "trip-7", owner = owner))

        store.finishRun("trip-7")

        val state = store.loadRun("trip-7")!!.run.state.toString()
        assertFalse("Grand" in state, state)
        val decision = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann")
        val refused = assertFailsWith<ExecutionConflictException> { travel.resume("trip-7", owner, decision) }
        assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
        assertEquals(0, bookings.get())
    }
}
