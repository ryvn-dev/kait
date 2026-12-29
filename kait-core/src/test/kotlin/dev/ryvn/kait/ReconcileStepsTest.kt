@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
import kotlin.test.assertNotNull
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
        assertEquals("book:12", assertIs<ApprovalCall.Unknown>(callTool(runId)).unknown.key)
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

    /** A turn whose refund lost its answer; its model asks for the refund once more after reading [settled] when [asksAgain]. */
    private suspend fun refundSettledWith(settled: String, repeat: WriteRepeat?, asksAgain: Boolean): Refunded {
        val keys = mutableListOf<String>()
        val read = mutableListOf<Message.ToolOutput>()
        val turns = InMemoryExecutionStore()
        val handler: suspend (RoomOrder, Unit, String) -> String = { _, _, key ->
            keys += key
            if (keys.size == 1) throw IOException("reset") else "refunded"
        }
        val desk = createAgent {
            executionStore = turns
            model = FakeModel { request ->
                val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
                read += outputs
                val asks = outputs.isEmpty() || asksAgain && outputs.size == 1 && outputs.single().text == settled
                val call = ToolCall("c${outputs.size}", "refund", buildJsonObject { put("room", "12") })
                ModelResponse(if (asks) Message.Assistant("", listOf(call)) else Message.Assistant("done"))
            }
            tools {
                val allow: suspend (RoomOrder, Unit) -> ToolDecision = { _, _ -> ToolDecision.Allow }
                if (repeat == null) {
                    writeTool<RoomOrder>("refund", "Refunds a room.", allow, { order, _ -> "refund:${order.room}" }, handler = handler)
                } else {
                    writeTool<RoomOrder>("refund", "Refunds a room.", allow, repeat, handler = handler)
                }
            }
        }
        assertFailsWith<ExecutionConflictException> { desk.start("Refund room 12", runId = "r1", owner = null) }
        turns.reconcileCompleted("r1", turns.loadRun("r1")!!.outcomeUnknown.single().step, settled)

        assertIs<Turn.Completed>(desk.resume("r1", owner = null))
        return Refunded(keys, read.first { it.text == settled })
    }

    private class Refunded(val keys: List<String>, val read: Message.ToolOutput)

    @Test
    fun `a write settled as done with a sentence for its answer is read so, and is not made again`() = runTest {
        val settled = "The bank has this refund; its receipt is not known."
        for (repeat in listOf(null, WriteRepeat.NewWrite)) {
            val refund = refundSettledWith(settled, repeat, asksAgain = false)
            assertEquals(1 to false, refund.keys.size to refund.read.isError, "$repeat")
        }

        val underKey = refundSettledWith(settled, repeat = null, asksAgain = true).keys
        assertEquals(listOf("refund:12", "refund:12"), underKey, "the bank tells the second request by its key")

        val declaredNew = refundSettledWith(settled, WriteRepeat.NewWrite, asksAgain = true).keys
        assertEquals(2, declaredNew.toSet().size, "NewWrite says that a second request is a second refund")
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
    fun `a leased run is reconciled under the caller's lease or one of its own, and refused while another worker holds it`() = runTest {
        for (run in listOf("leased", "own", "failed")) store.withRunLease(run) { leaveStarted(run) }
        val held = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val worker = async { store.withRunLease("leased") { held.complete(Unit); leave.await() } }
        held.await()

        for (reconcile in listOf<suspend () -> Unit>(
            { store.reconcileCompleted("leased", step, RoomBooking("H-42")) }, { store.reconcileFailed("leased", step, "no room") },
        )) {
            val refused = assertFailsWith<ExecutionConflictException> { reconcile() }
            assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
            assertNotNull(refused.leaseUntil)
        }
        assertIs<StepRecord.Started>(store.loadRun("leased")!!.stepRecord(step))
        leave.complete(Unit)
        worker.await()

        store.reconcileCompleted("leased", step, RoomBooking("H-42"))
        store.withRunLease("own") { store.reconcileCompleted("own", step, RoomBooking("H-42")) }
        store.reconcileFailed("failed", step, "no room")
        for (run in listOf("leased", "own")) {
            assertEquals(RoomBooking("H-42"), store.withRunLease(run) { book(run) { error("must not run again") } })
        }
        assertIs<StepRecord.Failed>(store.loadRun("failed")!!.stepRecord(step))
        val again = assertFailsWith<ExecutionConflictException> { store.reconcileFailed("leased", step, "no room") }
        assertEquals(ExecutionConflictReason.StepCompleted, again.reason)
    }

    @Test
    fun `of two people who reconcile a step at once one wins, and the other reads what was recorded`() = runBlocking<Unit> {
        repeat(20) { round ->
            val run = "two-$round"
            store.withRunLease(run) { leaveStarted(run) }
            val people = listOf("H-1", "H-2").map { room ->
                async(Dispatchers.Default) { room to runCatching { store.reconcileCompleted(run, step, RoomBooking(room)) }.exceptionOrNull() }
            }.awaitAll()

            val winner = people.single { it.second == null }.first
            val refused = assertIs<ExecutionConflictException>(people.single { it.second != null }.second)
            assertTrue(refused.reason in setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepCompleted), "$refused")
            assertEquals(RoomBooking(winner), store.withRunLease(run) { book(run) { error("must not run again") } })
        }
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
