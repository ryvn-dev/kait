@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class RoomBooking(val reference: String, val nights: Int = 1)

@Serializable
private data class RoomOrder(val room: String)

/** Started steps settled with reconcileCompleted and reconcileFailed: what is recorded, read back and refused. */
class ReconcileStepsTest {
    private val store = InMemoryExecutionStore()
    private val step = StepKey("book", 1)
    private val blocks = AtomicInteger()
    private val handlers = AtomicInteger()

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        executionStore = store
        tools {
            writeTool<RoomOrder>(
                "book_room", "Books a room.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { order, _ -> "book:${order.room}" },
                approval = requireApproval(
                    principal = { _, _ -> "sam" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "rates@1" },
                    approvers = { _, by -> by.startsWith("manager-") }, expiresIn = 10.minutes,
                ),
            ) { _, _, _ ->
                handlers.incrementAndGet()
                throw IOException("reset")
            }
        }
    }

    private suspend fun book(runId: String, block: () -> RoomBooking = { throw IOException("reset") }): RoomBooking =
        agent.runScope(store, runId) {
            durableStep<RoomBooking>("book", 1, boundTo = "room-12") {
                blocks.incrementAndGet()
                block()
            }
        }

    private suspend fun leaveStarted(runId: String) {
        assertFailsWith<UnknownToolOutcomeException> { book(runId) }
        assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(step))
    }

    private suspend fun callTool(runId: String): ApprovalCall = agent.runScope(store, runId) {
        callAfterApproval(
            "book", 1, "book_room", buildJsonObject { put("room", "12") }, "sam", "acme", "rates@1",
            Instant.now().plusSeconds(1_800),
        )
    }

    private suspend fun leaveToolStarted(runId: String) {
        val waiting = assertIs<ApprovalCall.Waiting>(callTool(runId))
        store.decideApproval(runId, waiting.approval.approvalId, true, "manager-ann")
        assertEquals(ToolCallOutcome.Unknown, assertIs<ApprovalCall.Done>(callTool(runId)).result.outcome)
        assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(step))
    }

    @Test
    fun `a step reconciled as completed is recorded as the runtime records it and returned without its block`() = runTest {
        leaveStarted("lost")
        book("answered") { RoomBooking("H-42", nights = 2) }
        blocks.set(0)

        store.reconcileCompleted("lost", step, RoomBooking("H-42", nights = 2))

        val reconciled = assertIs<StepRecord.Completed>(store.loadRun("lost")!!.stepRecord(step))
        val answered = assertIs<StepRecord.Completed>(store.loadRun("answered")!!.stepRecord(step))
        assertEquals(answered.result, reconciled.result)
        assertEquals(RoomBooking("H-42", nights = 2), book("lost") { error("must not run again") })
        assertEquals(0, blocks.get())
    }

    @Test
    fun `a step reconciled as failed throws the reason on the next call and never runs its block`() = runTest {
        leaveStarted("lost")
        blocks.set(0)

        store.reconcileFailed("lost", step, "the hotel has no booking under booking-42")

        val failed = assertFailsWith<DurableStepFailedException> { book("lost") { error("must not run again") } }
        assertEquals("the hotel has no booking under booking-42", failed.recordedMessage)
        assertEquals(0, blocks.get())
    }

    @Test
    fun `an approved call reconciled as completed or failed answers with that result and calls no handler`() = runTest {
        for (runId in listOf("text", "object", "declined")) leaveToolStarted(runId)
        handlers.set(0)

        store.reconcileCompleted("text", step, "booked as H-42")
        store.reconcileCompleted("object", step, RoomBooking("H-42", nights = 2))
        store.reconcileFailed("declined", step, "the hotel is full")

        val text = assertIs<ApprovalCall.Done>(callTool("text")).result
        assertEquals("booked as H-42" to ToolCallOutcome.Completed, text.text to text.outcome)
        val structured = assertIs<ApprovalCall.Done>(callTool("object")).result
        assertEquals("""{"reference":"H-42","nights":2}""" to ToolCallOutcome.Completed, structured.text to structured.outcome)
        val declined = assertIs<ApprovalCall.Done>(callTool("declined")).result
        assertEquals("the hotel is full" to ToolCallOutcome.Failed, declined.text to declined.outcome)
        assertEquals(0, handlers.get())
    }

    @Test
    fun `a step that ended is refused and its record stays`() = runTest {
        book("done") { RoomBooking("H-1") }
        assertFailsWith<ToolException> { book("declined") { throw ToolException("book", "full") } }
        val before = listOf("done", "declined").map { store.loadRun(it)!!.run.version }

        val refused = listOf(
            assertFailsWith<ExecutionConflictException> { store.reconcileCompleted("done", step, RoomBooking("H-1")) },
            assertFailsWith<ExecutionConflictException> { store.reconcileFailed("done", step, "not booked") },
            assertFailsWith<ExecutionConflictException> { store.reconcileCompleted("declined", step, RoomBooking("H-1")) },
            assertFailsWith<ExecutionConflictException> { store.reconcileFailed("declined", step, "not booked") },
        )

        assertEquals(
            listOf(
                ExecutionConflictReason.StepCompleted, ExecutionConflictReason.StepCompleted,
                ExecutionConflictReason.StepFailed, ExecutionConflictReason.StepFailed,
            ),
            refused.map { it.reason },
        )
        assertEquals(before, listOf("done", "declined").map { store.loadRun(it)!!.run.version })
    }

    @Test
    fun `a missing run, a step never started and a step of the application's own are refused`() = runTest {
        val missing = assertFailsWith<ExecutionConflictException> { store.reconcileCompleted("nowhere", step, "paid") }
        assertEquals(ExecutionConflictReason.RunNotFound, missing.reason)
        leaveStarted("lost")

        val never = assertFailsWith<IllegalArgumentException> {
            store.reconcileFailed("lost", StepKey("book", 2), "not booked")
        }
        assertTrue("'book' version 2 of run 'lost' was never started" in never.message!!, never.message)
        // The same advice as KAIT-E123 gives for the write: never again before the other system answered.
        for (message in listOf(never.message!!, UnknownToolOutcomeException("book", "booking-42").message!!)) {
            assertTrue(Regex("under (it|that key) only once (it|the other system) says that (it|the write) did not take effect") in message, message)
        }

        val created = store.saveRun("own", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        store.startStep("own", step, buildJsonObject { put("key", "booking-42") }, created)
        val own = assertFailsWith<IllegalArgumentException> { store.reconcileCompleted("own", step, "booked") }
        assertTrue("completeStep or failStep" in own.message!!, own.message)
        assertIs<StepRecord.Started>(store.loadRun("own")!!.stepRecord(step))
    }

    @Test
    fun `a leased run is reconciled only under its lease`() = runTest {
        store.withRunLease("leased") { leaveStarted("leased") }

        val outside = assertFailsWith<ExecutionConflictException> {
            store.reconcileCompleted("leased", step, RoomBooking("H-42"))
        }

        assertEquals(ExecutionConflictReason.StaleVersion, outside.reason)
        assertIs<StepRecord.Started>(store.loadRun("leased")!!.stepRecord(step))
        store.withRunLease("leased") { store.reconcileCompleted("leased", step, RoomBooking("H-42")) }
        val resumed = store.withRunLease("leased") { book("leased") { error("must not run again") } }
        assertEquals(RoomBooking("H-42"), resumed)
    }

    @Test
    fun `an outcome is recorded again when the store loses its connection`() = runTest {
        leaveStarted("lost")
        val tries = AtomicInteger()
        val flaky = object : ExecutionStore by store {
            override suspend fun completeStep(
                runId: String,
                step: StepKey,
                result: JsonElement,
                expectedVersion: Long,
            ): Long {
                if (tries.incrementAndGet() < 3) {
                    throw StoreConnectionException(runId, step, "The connection was lost.", IOException("reset"))
                }
                return store.completeStep(runId, step, result, expectedVersion)
            }
        }

        flaky.reconcileCompleted("lost", step, RoomBooking("H-42"))

        assertEquals(3, tries.get())
        assertEquals(RoomBooking("H-42"), book("lost") { error("must not run again") })
    }
}
