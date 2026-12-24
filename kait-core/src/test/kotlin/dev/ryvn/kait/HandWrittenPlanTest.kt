@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

/**
 * What a plan written by hand does today when each of its steps is a turn that may write and wait for a person: the
 * plan's position is stored nowhere, so the second entry cannot pass a finished step, or repeats its write, or runs a
 * stored turn under another step's name.
 */
class HandWrittenPlanTest {
    @Serializable
    class OrderRef(val order: String)

    private val owner = TurnOwner(principal = "ann", tenant = "acme")
    private val store = InMemoryExecutionStore()
    private val effects = mutableListOf<String>()

    private val executor: SimpleAgent = createAgent {
        model = FakeModel.byPrompt(
            "Charge order 7" to listOf(FakeStep.toolCall("charge", buildJsonObject { put("order", "7") }), FakeStep.reply("charged 7")),
            "Refund order 3" to listOf(FakeStep.toolCall("refund", buildJsonObject { put("order", "3") }), FakeStep.reply("refunded 3")),
            "Email the customer" to listOf(FakeStep.reply("emailed")),
        )
        executionStore = store
        tools {
            writeTool<OrderRef>("charge", "Charges an order.", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { order, _, key ->
                effects += "charge ${order.order} $key"
                "ok"
            }
            writeTool<OrderRef>(
                "refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> "refund:${order.order}" },
                approval = requireApproval(
                    principal = { _, _ -> "ann" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                    approvers = { _, by -> by == "manager" }, expiresIn = 30.minutes,
                ),
            ) { order, _, key ->
                effects += "refund ${order.order} $key"
                "ok"
            }
        }
    }

    private val plan = listOf("Charge order 7", "Refund order 3")

    private suspend fun approveStepOne(turnRunId: String = "plan-1/step-1") {
        val waiting = store.loadRun(turnRunId)!!.approvals.single()
        executor.decide(turnRunId, owner, ApprovalDecision.approve(waiting.approvalId, by = "manager"))
    }

    @Test
    fun `current behaviour - a hand-written plan that starts or resumes each step cannot pass a finished step`() = runBlocking {
        suspend fun enter(): String = executor.runScope(store, "plan-1") {
            for ((index, step) in plan.withIndex()) {
                val id = "plan-1/step-$index"
                val turn = if (store.loadRun(id) == null) executor.start(step, runId = id, owner = owner) else executor.resume(id, owner)
                if (turn is Turn.AwaitingApproval) return@runScope "waiting"
            }
            "done"
        }

        assertEquals("waiting", enter())
        approveStepOne()
        val stuck = assertFailsWith<ExecutionConflictException> { enter() }

        assertEquals(ExecutionConflictReason.RunFinished, stuck.reason)
        assertEquals(listOf("charge 7 plan-1/step-0:0:0"), effects, "the approved refund never runs")
        assertEquals(finishedTurnFields, store.loadRun("plan-1/step-0")!!.run.state.jsonObject.keys, "the finished step keeps no answer")
    }

    @Test
    fun `current behaviour - a hand-written plan with a new run id for each entry charges twice`() = runBlocking {
        suspend fun enter(entry: Int): String = executor.runScope(store, "plan-1") {
            for ((index, step) in plan.withIndex()) {
                val turn = executor.start(step, runId = "plan-1/step-$index/entry-$entry", owner = owner)
                if (turn is Turn.AwaitingApproval) return@runScope "waiting"
            }
            "done"
        }

        assertEquals("waiting", enter(1))
        approveStepOne("plan-1/step-1/entry-1")
        assertEquals("waiting", enter(2), "the approval of the first entry is not found by the second")

        assertEquals(listOf("charge 7 plan-1/step-0/entry-1:0:0", "charge 7 plan-1/step-0/entry-2:0:0"), effects)
    }

    @Test
    fun `current behaviour - a hand-written plan asked from a model again runs a stored turn under another step's name`() = runBlocking {
        val planner = createAgent { model = FakeModel.scripted("Charge order 7\nRefund order 3", "Refund order 3\nEmail the customer") }
        suspend fun enter(): String = executor.runScope(store, "plan-1") {
            val steps = planner.invoke("Settle the complaint").text.lines()
            val did = mutableListOf<String>()
            for ((index, step) in steps.withIndex()) {
                val id = "plan-1/step-$index"
                val stored = store.loadRun(id)
                if (stored?.run?.status == RunStatus.Finished) {
                    did += "$step: skipped"
                    continue
                }
                val turn = if (stored == null) executor.start(step, runId = id, owner = owner) else executor.resume(id, owner)
                if (turn is Turn.AwaitingApproval) return@runScope "waiting"
                did += "$step: ${(turn as Turn.Completed).result.text}"
            }
            did.joinToString("; ")
        }

        assertEquals("waiting", enter())
        approveStepOne()

        assertEquals("Refund order 3: skipped; Email the customer: refunded 3", enter(), "nothing failed, and no email was sent")
        assertEquals(listOf("charge 7 plan-1/step-0:0:0", "refund 3 refund:3"), effects)
    }

    @Test
    @Ignore("A run scope has no step that holds a turn yet: a turn that writes is refused in a read step and a durable step is never entered again.")
    fun `a plan of two steps with an approval between its entries makes each write once`() = runBlocking {
        // Given a plan kept in a read step, ["Charge order 7", "Refund order 3"], and an agent whose refund needs a manager.
        // When the plan's scope is entered, the manager approves the refund, and the scope is entered again:
        //   each entry calls turnStep("step-<index>", 1, <the step's sentence>, owner) for every step in order
        //   and returns at the first turn that is not completed.
        // Then the first entry returns the turn that waits for the approval, with the charge made once,
        //   the second entry reads step 0 from its record without a model call and without a second charge,
        //   runs the approved refund once under the approval the first entry asked for,
        //   and returns that every step is done.
        missingRuntime("KaitRunScope.turnStep(id, version, message, owner)")
    }
}
