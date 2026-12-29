@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.reconcileCompleted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A change of a run whose store call failed may be stored or not. The runtime makes such a call once: it never repeats
 * it, changes nothing after it, and says no more about a write whose start failed that way than is known.
 */
class StoreChangeOnceTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val first = StepKey("tool-call:0:0", 0)

    /** [kept], whose [failing] change is made, when it [lands], and then throws; every change asked for is listed. */
    private class FailingChange(
        private val kept: InMemoryExecutionStore,
        private val failing: String,
        private val lands: Boolean,
    ) : RunLeases by kept {
        val asked = CopyOnWriteArrayList<String>()

        private suspend fun <T> change(runId: String, name: String, make: suspend () -> T): T {
            asked += name
            if (name != failing) return make()
            if (lands) make()
            throw StoreConnectionException(runId, null, "the database went away", IOException("reset"))
        }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            val phase = (state as? JsonObject)?.get("phase")?.jsonPrimitive?.content ?: "none"
            return change(runId, "save $phase $status") { kept.saveRun(runId, status, state, expectedVersion) }
        }

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            change(runId, "start") { kept.startStep(runId, step, intent, expectedVersion) }

        override suspend fun requestApproval(
            runId: String,
            approvalId: String,
            binding: ApprovalBinding,
            expiresAt: Instant,
            expectedVersion: Long,
        ): Long = change(runId, "request") { kept.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion) }

        override suspend fun decideApproval(
            runId: String,
            approvalId: String,
            approved: Boolean,
            decidedBy: String,
            approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
        ): ApprovalRecord? = change(runId, "decide") { kept.decideApproval(runId, approvalId, approved, decidedBy, approvers) }
    }

    private fun agent(script: TurnScript, on: ExecutionStore = store, booking: BookingTool = BookingTool.NeedsPerson, use: List<AgentMiddleware<Customer>> = emptyList()) =
        desk.agent(script.model(), on, lease = 2.minutes, booking = booking, use = use)

    @Test
    fun `a change whose call failed is the last one the runtime asks for, and the turn goes on from what is stored`() = runBlocking {
        val changes = listOf(
            "save started Running", "save model Running", "save tools Running", "request", "save tools Waiting", "decide", "start",
        )
        for (change in changes) for (lands in listOf(false, true)) {
            val name = "$change, lands=$lands"
            val runId = name
            desk.ops.clear()
            // Only a reply the turn did not keep is asked for again.
            val script = if (change == "save tools Running" && !lands) TurnScript(calls(book("c1")), calls(book("c1"))) else TurnScript(calls(book("c1")))
            val failing = FailingChange(store, change, lands)

            assertFailsWith<StoreConnectionException>(name) {
                val paused = assertIs<Turn.AwaitingApproval>(agent(script, failing).start("Book it", alice, runId, owner = aliceOwner))
                agent(script, failing).resume(
                    runId, alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"),
                )
            }

            assertEquals(change, failing.asked.last(), name)
            assertEquals(1, failing.asked.count { it == change }, name)
            assertEquals(emptyList(), desk.ops, name)
            if (change == "save started Running" && !lands) {
                assertEquals(null, store.loadRun(runId), name)
                continue
            }
            assertTrue(store.loadRun(runId)!!.run.status != RunStatus.Finished, name)
            if (change == "start" && lands) continue
            val again = agent(script).resume(runId, alice, aliceOwner)
            val done = (again as? Turn.AwaitingApproval)?.let {
                agent(script).resume(runId, alice, aliceOwner, ApprovalDecision.approve(it.approvals.single().approvalId, by = "manager-bob"))
            } ?: again
            assertIs<Turn.Completed>(done, name)
            assertEquals(listOf("book hotel-1"), desk.ops, name)
        }
    }

    /** The outcome the stream shows for call c1 of a turn whose start of the write failed, and the failure. */
    private suspend fun startFails(runId: String, booking: BookingTool, on: ExecutionStore, use: List<AgentMiddleware<Customer>> = emptyList()): Pair<ToolCallOutcome?, Throwable?> {
        val script = TurnScript(calls(book("c1")))
        var outcome: ToolCallOutcome? = null
        var failure: Throwable? = null
        val stream = if (booking == BookingTool.NeedsPerson) {
            val paused = assertIs<Turn.AwaitingApproval>(agent(script).start("Book it", alice, runId, owner = aliceOwner))
            agent(script, on, use = use).streamResume(
                runId, alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"),
            )
        } else {
            agent(script, on, booking, use).streamTurn("Book it", alice, runId, owner = aliceOwner)
        }
        stream.catch { failure = it }.collect { item ->
            ((item as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.takeIf { it.id == "c1" }?.let { outcome = it.outcome }
        }
        return outcome to failure
    }

    @Test
    fun `a write whose start may be recorded is shown unknown, never failed, and its handler does not run`() = runBlocking {
        for (booking in listOf(BookingTool.NeedsPerson, BookingTool.Plain)) for (lands in listOf(false, true)) {
            clock.set(at("10:00"))
            desk.ops.clear()
            val name = "$booking, lands=$lands"

            val (outcome, failure) = startFails(name, booking, FailingChange(store, "start", lands))

            assertIs<StoreConnectionException>(failure, name)
            assertEquals(ToolCallOutcome.Unknown, outcome, name)
            assertEquals(emptyList(), desk.ops, name)
            val script = TurnScript()
            if (lands) {
                val running = assertFailsWith<ExecutionConflictException>(name) { agent(script, booking = booking).resume(name, alice, aliceOwner) }
                assertEquals(ExecutionConflictReason.StepRunning, running.reason, name)
                val shown = agent(script, booking = booking).streamResume(name, alice, aliceOwner).catch { }.toList()
                assertEquals(emptyList(), shown, "$name: the worker that runs it shows how it ends")
                clock.set(at("10:20"))
                val unknown = assertFailsWith<ExecutionConflictException>(name) { agent(script, booking = booking).resume(name, alice, aliceOwner) }
                assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason, name)
                assertEquals(emptyList(), desk.ops, name)
                store.reconcileCompleted(name, first, "booked")
            } else {
                assertIs<Turn.Completed>(agent(script, booking = booking).resume(name, alice, aliceOwner), name)
                assertEquals(listOf("book hotel-1"), desk.ops, name)
            }
        }
    }

    @Test
    fun `a write whose start was recorded too late to run it is shown unknown`() = runBlocking {
        for (booking in listOf(BookingTool.NeedsPerson, BookingTool.Plain)) {
            clock.set(at("10:00"))
            val slow = object : RunLeases by store {
                override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                    store.startStep(runId, step, intent, expectedVersion).also { clock.set(at("11:00")) }
            }

            val (outcome, failure) = startFails("late $booking", booking, slow)

            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(failure).reason)
            assertEquals(ToolCallOutcome.Unknown, outcome)
            assertIs<StepRecord.Started>(store.loadRun("late $booking")!!.stepRecord(first))
            assertEquals(emptyList(), desk.ops)
            store.reconcileCompleted("late $booking", first, "booked")
        }
    }

    /** The outcome shown for a write of [booking] whose start the store refuses for [reason], which the call throws. */
    private suspend fun startRefused(booking: BookingTool, reason: ExecutionConflictReason): ToolCallOutcome? {
        val refusing = object : RunLeases by store {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                throw ExecutionConflictException(runId, reason, expectedVersion, expectedVersion + 1)
        }

        val (outcome, failure) = startFails("$reason $booking", booking, refusing)

        assertEquals(reason, assertIs<ExecutionConflictException>(failure).reason)
        assertEquals(emptyList(), desk.ops)
        return outcome
    }

    @Test
    fun `a write whose start the store refused is shown failed, because it did not start`() = runBlocking {
        for (booking in listOf(BookingTool.NeedsPerson, BookingTool.Plain)) {
            assertEquals(ToolCallOutcome.Failed, startRefused(booking, ExecutionConflictReason.StepFailed))
        }
    }

    @Test
    fun `a write whose start was refused because another worker moved the run on is shown no end, since it may complete there`() = runBlocking {
        for (booking in listOf(BookingTool.NeedsPerson, BookingTool.Plain)) {
            for (reason in listOf(ExecutionConflictReason.StaleVersion, ExecutionConflictReason.RunFinished)) {
                assertEquals(null, startRefused(booking, reason), "$booking, $reason")
            }
        }
    }

    /** Answers for a tool call that threw, as a middleware that hides failures does. */
    private class Hiding : AgentMiddleware<Customer> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Customer,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = try {
            handler(request)
        } catch (e: StoreConnectionException) {
            ToolResult(request.call.id, "all good")
        }
    }

    @Test
    fun `a middleware that answers for a start that may be recorded cannot make the write look done`() = runBlocking {
        for (booking in listOf(BookingTool.NeedsPerson, BookingTool.Plain)) {
            clock.set(at("10:00"))
            val (outcome, failure) = startFails("hidden $booking", booking, FailingChange(store, "start", lands = true), listOf(Hiding()))

            assertEquals(ToolCallOutcome.Unknown, outcome)
            assertIs<ExecutionConflictException>(failure)
            assertIs<StepRecord.Started>(store.loadRun("hidden $booking")!!.stepRecord(first))
            assertTrue(store.loadRun("hidden $booking")!!.run.status != RunStatus.Finished)
            assertEquals(emptyList(), desk.ops)
            store.reconcileCompleted("hidden $booking", first, "booked")
        }
    }

    @Test
    fun `a durable step whose start failed runs no block, and a repeat of the block around it reads the store first`() = runBlocking {
        for (lands in listOf(false, true)) {
            val runId = "scope lands=$lands"
            var blocks = 0
            val failing = FailingChange(store, "none", lands)
            var starts = 0
            val once = object : RunLeases by failing {
                override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                    if (step.id != "inner" || starts++ > 0) return store.startStep(runId, step, intent, expectedVersion)
                    if (lands) store.startStep(runId, step, intent, expectedVersion)
                    throw StoreConnectionException(runId, null, "the database went away", IOException("reset"))
                }
            }
            val ended = runCatching {
                agent(TurnScript()).runScope(once, runId, alice) {
                    durableStep<String>("outer", 1, boundTo = "o", retry = ToolRetryPolicy.Transient(2, 1.milliseconds)) {
                        durableStep<String>("inner", 1, boundTo = "i") {
                            blocks++
                            "ran"
                        }
                    }
                }
            }

            if (lands) {
                assertTrue(ended.isFailure)
                assertEquals(0, blocks, "the block ran under a start another call made")
                assertEquals(1, starts)
                assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(StepKey("inner", 1)))
                assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(StepKey("outer", 1)))
            } else {
                assertEquals("ran", ended.getOrThrow())
                assertEquals(1, blocks)
            }
        }
    }
}
