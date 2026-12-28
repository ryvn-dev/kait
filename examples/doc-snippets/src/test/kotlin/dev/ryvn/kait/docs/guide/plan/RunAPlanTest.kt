@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.plan

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.decide
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

@Serializable
class Order(val id: String)

class Plans(private val planner: SimpleAgent, private val executor: SimpleAgent, private val store: ExecutionStore) {
    // region plan
    suspend fun runPlan(planId: String, goal: String, owner: TurnOwner): Turn? = executor.runScope(store, planId) {
        val plan = readStep<List<String>>("plan", 1, boundTo = goal) { planner.invoke(goal).text.lines() }
        for ((i, step) in plan.withIndex()) {
            val turn = turnStep("step-$i", 1, step, owner)
            if (turn !is Turn.Completed) return@runScope turn // it waits for a person, or was stopped
        }
        null // every step is done
    }
    // endregion

    // region approve
    suspend fun approve(planId: String, goal: String, owner: TurnOwner, manager: String): Turn? {
        val turn = runPlan(planId, goal, owner)
        if (turn !is Turn.AwaitingApproval) return turn
        val decisions = turn.approvals.map { ApprovalDecision.approve(it.approvalId, by = manager) }
        executor.decide(turn.runId, owner, *decisions.toTypedArray())
        return runPlan(planId, goal, owner)
    }
    // endregion

    // region unknown
    suspend fun goOn(planId: String, goal: String, owner: TurnOwner, find: suspend (key: String) -> String?): Turn? {
        while (true) {
            try {
                return runPlan(planId, goal, owner)
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
                // e.runId is the run of the turn, not the plan's. Not found is no answer yet: call goOn again later.
                if (!recordIfFound(e.runId, e.step!!, find)) throw e
            }
        }
    }

    private suspend fun recordIfFound(runId: String, step: StepKey, find: suspend (key: String) -> String?): Boolean =
        (store as RunLeases).withRunLease(runId) {
            val write = store.loadRun(runId)!!.toolWrites().single { it.step == step }
            val found = find(write.idempotencyKey!!) ?: return@withRunLease false
            store.reconcileCompleted(runId, step, found)
            true
        }
    // endregion

    // region never-arrived
    suspend fun recordNeverArrived(e: ExecutionConflictException) =
        (store as RunLeases).withRunLease(e.runId) { store.reconcileFailed(e.runId, e.step!!, "It never arrived.") }
    // endregion
}

class RunAPlanTest {
    private var now = Instant.parse("2026-01-05T09:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: ZoneId) = this

        override fun instant() = now
    }
    private val store = InMemoryExecutionStore(clock = clock)
    private val bank = CountingSystem()
    private val owner = TurnOwner(principal = "ann", tenant = "acme")

    private val planner = FakeModel.byPrompt("Settle the orders" to listOf(FakeStep.reply("Charge order 7\nRefund order 3")))
    private val executor = FakeModel.byPrompt(
        "Charge order 7" to listOf(FakeStep.toolCall("charge", """{"id":"7"}"""), FakeStep.reply("Charged.")),
        "Refund order 3" to listOf(FakeStep.toolCall("refund", """{"id":"3"}"""), FakeStep.reply("Refunded.")),
    )

    /** What a process builds when it starts. */
    private fun process(): Plans {
        val worker = createAgent {
            model = executor
            executionStore = store
            tools {
                writeTool<Order>("charge", "Charges an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "charge-${it.id}" }) { _, _, key ->
                    bank.act(key)
                }
                writeTool<Order>(
                    "refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "refund-${it.id}" },
                    approval = requireApproval(
                        principal = { _, _ -> "ann" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "manager" }, expiresIn = 1.hours,
                    ),
                ) { _, _, key -> bank.act(key) }
            }
        }
        return Plans(createAgent { model = planner }, worker, store)
    }

    @Test
    fun `a plan goes on in another process after a person approved and asks for nothing again`() = runBlocking<Unit> {
        assertIs<Turn.AwaitingApproval>(process().runPlan("plan-1", "Settle the orders", owner))
        assertEquals(listOf("charge-7"), bank.effects)

        assertNull(process().approve("plan-1", "Settle the orders", owner, manager = "manager"))
        assertEquals(listOf("charge-7", "refund-3"), bank.effects)

        val asked = planner.requests.size to executor.requests.size
        assertNull(process().runPlan("plan-1", "Settle the orders", owner))
        assertEquals(1 to 4, asked)
        assertEquals(asked, planner.requests.size to executor.requests.size, "a plan that is done is read back")
        assertEquals(listOf("charge-7", "refund-3"), bank.effects)
    }

    @Test
    fun `a plan whose write lost its answer goes on once the bank was asked`() = runBlocking<Unit> {
        bank.loseNextAnswer()
        assertFailsWith<ExecutionConflictException> { process().runPlan("plan-1", "Settle the orders", owner) }
        now = now.plusSeconds(600) // the lease of the write is over

        assertIs<Turn.AwaitingApproval>(process().goOn("plan-1", "Settle the orders", owner, bank::find))

        assertEquals(listOf("charge-7"), bank.effects)
    }

    @Test
    fun `a write that is not found stays open until it is found`() = runBlocking<Unit> {
        bank.loseNextAnswer()
        assertFailsWith<ExecutionConflictException> { process().runPlan("plan-1", "Settle the orders", owner) }
        now = now.plusSeconds(600)

        val unknown = assertFailsWith<ExecutionConflictException> { process().goOn("plan-1", "Settle the orders", owner) { null } }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertIs<StepRecord.Started>(store.loadRun(unknown.runId)!!.stepRecord(unknown.step!!))

        assertIs<Turn.AwaitingApproval>(process().goOn("plan-1", "Settle the orders", owner, bank::find))
        assertEquals(listOf("charge-7"), bank.effects)
    }

    @Test
    fun `a plan goes on after a write that can no longer arrive was recorded as failed`() = runBlocking<Unit> {
        bank.failNext(IOException("The connection dropped before the request went out."))
        assertFailsWith<ExecutionConflictException> { process().runPlan("plan-1", "Settle the orders", owner) }
        now = now.plusSeconds(600)
        val unknown = assertFailsWith<ExecutionConflictException> { process().goOn("plan-1", "Settle the orders", owner, bank::find) }

        process().recordNeverArrived(unknown)

        assertIs<Turn.AwaitingApproval>(process().goOn("plan-1", "Settle the orders", owner, bank::find))
        assertEquals(emptyList(), bank.effects)
        val read = executor.requests.last { request -> request.messages.any { "Charge order 7" in it.toString() } }
        assertContains(read.messages.last().toString(), "It never arrived.")
    }
}
