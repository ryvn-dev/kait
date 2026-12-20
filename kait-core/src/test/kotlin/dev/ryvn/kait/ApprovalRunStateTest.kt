@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@Serializable
private data class OrderRefund(val orderId: String, val amount: Int)

private class RefundClerk(val principal: String, val canRefund: Boolean)

/** The run state belongs to the application: callAfterApproval never reads, rewrites or depends on it. */
class ApprovalRunStateTest {
    private val wallClock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = wallClock)
    private val refunds = CopyOnWriteArrayList<String>()
    private val agent: Agent<RefundClerk> = createAgent<RefundClerk> {
        model = FakeModel.ofSteps()
        clock = wallClock
        tools {
            writeTool<OrderRefund>(
                "refund",
                "Refund an order",
                allow = { _, clerk -> if (clerk.canRefund) ToolDecision.Allow else ToolDecision.Deny("no refund authority") },
                idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
            ) { refund, _, key ->
                refunds += key
                "refunded ${refund.orderId}"
            }
        }
    }

    private suspend fun refund(runId: String = RUN): ApprovalCall =
        agent.runScope(store, runId, RefundClerk("alice", canRefund = true)) {
            callAfterApproval(
                id = "refund",
                version = 1,
                toolName = "refund",
                arguments = buildJsonObject {
                    put("orderId", "o-1")
                    put("amount", 40)
                },
                principal = "alice",
                tenant = "acme",
                domainVersion = "o-1@3",
                expiresAt = at("12:00"),
            )
        }

    private suspend fun saveOwnState(state: JsonElement, runId: String = RUN) {
        val current = store.loadRun(runId)
        store.saveRun(
            runId,
            current?.run?.status ?: RunStatus.Running,
            state,
            current?.run?.version ?: RunSnapshot.NO_VERSION,
        )
    }

    private suspend fun stateOf(runId: String = RUN): JsonElement = store.loadRun(runId)!!.run.state

    private suspend fun approve(approval: ApprovalRecord, approved: Boolean = true) {
        store.decideApproval(approval.binding.runId, approval.approvalId, approved, decidedBy = "manager-bob")
    }

    @Test
    fun `an application state in its own format is left alone and the approved call runs`() = runTest {
        val cart = buildJsonObject { put("cart", "c-9") }
        saveOwnState(cart)

        val waiting = assertIs<ApprovalCall.Waiting>(refund())
        assertEquals(cart, stateOf())
        approve(waiting.approval)
        val done = assertIs<ApprovalCall.Done>(refund())

        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals("refunded o-1", done.result.text)
        assertEquals(cart, stateOf())
        assertEquals(listOf("refund:o-1"), refunds.toList())
    }

    @Test
    fun `fields the application keeps in its state survive an approval request`() = runTest {
        val own = buildJsonObject {
            put("v", 1)
            put("note", "customer called twice")
        }
        saveOwnState(own)

        assertIs<ApprovalCall.Waiting>(refund())

        assertEquals(own, stateOf())
        assertEquals(RunStatus.Waiting, store.loadRun(RUN)!!.run.status)
    }

    @Test
    fun `an application save after the decision keeps the approved decision`() = runTest {
        val waiting = assertIs<ApprovalCall.Waiting>(refund())
        approve(waiting.approval)
        saveOwnState(JsonObject(emptyMap()))

        val done = assertIs<ApprovalCall.Done>(refund())
        val again = assertIs<ApprovalCall.Done>(refund())

        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals("refunded o-1", again.result.text)
        assertEquals(listOf("refund:o-1"), refunds.toList())
        val stored = store.loadRun(RUN)!!
        assertEquals(listOf(waiting.approval.approvalId), stored.approvals.map { it.approvalId })
        assertEquals(ApprovalState.Approved, stored.approvals.single().state)
        assertEquals(JsonObject(emptyMap()), stored.run.state)
    }

    @Test
    fun `an application save while the approval is pending keeps it pending`() = runTest {
        val waiting = assertIs<ApprovalCall.Waiting>(refund())
        saveOwnState(JsonObject(emptyMap()))

        val stillWaiting = assertIs<ApprovalCall.Waiting>(refund())
        approve(stillWaiting.approval)
        val done = assertIs<ApprovalCall.Done>(refund())

        assertEquals(waiting.approval.approvalId, stillWaiting.approval.approvalId)
        assertEquals(1, store.loadRun(RUN)!!.approvals.size)
        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals(listOf("refund:o-1"), refunds.toList())
    }

    @Test
    fun `an approval works over any shape of application state`() = runTest {
        val shapes = listOf(
            JsonArray(listOf(JsonPrimitive("line-1"))),
            JsonPrimitive("draft"),
            JsonNull,
            JsonPrimitive(7),
            buildJsonObject { put("v", "not a number") },
            buildJsonObject { put("approvals", "the application's own field") },
        )
        shapes.forEachIndexed { index, shape ->
            val runId = "refund-shape-$index"
            val later = shapes[(index + 1) % shapes.size]
            saveOwnState(shape, runId)

            val waiting = assertIs<ApprovalCall.Waiting>(refund(runId), "state $shape")
            assertEquals(shape, stateOf(runId), "state $shape")
            approve(waiting.approval)
            saveOwnState(later, runId)
            val done = assertIs<ApprovalCall.Done>(refund(runId), "state $shape")

            assertEquals(ToolCallOutcome.Completed, done.result.outcome, "state $shape")
            assertEquals(later, stateOf(runId), "state $shape")
        }
        assertEquals(shapes.size, refunds.size)
    }

    @Test
    fun `a denial stays final whatever the application saves afterwards`() = runTest {
        val waiting = assertIs<ApprovalCall.Waiting>(refund())
        approve(waiting.approval, approved = false)
        saveOwnState(JsonPrimitive("after the denial"))

        val denied = assertIs<ApprovalCall.Done>(refund())
        saveOwnState(JsonArray(emptyList()))
        val again = assertIs<ApprovalCall.Done>(refund())

        assertEquals(ToolCallOutcome.Rejected, denied.result.outcome)
        assertEquals(denied.result.text, again.result.text)
        assertEquals(JsonArray(emptyList()), stateOf())
        assertEquals(emptyList(), refunds.toList())
    }

    @Test
    fun `a step result the application recorded by hand is returned whatever its shape, its record kind deciding success`() = runTest {
        val step = StepKey("refund", 1)
        val cases = listOf(
            Triple(true, buildJsonObject {
                put("v", 1)
                put("outcome", "failed")
                put("text", "refund confirmed by the bank")
            }, ToolCallOutcome.Completed to "refund confirmed by the bank"),
            Triple(false, buildJsonObject {
                put("v", 1)
                put("outcome", "completed")
                put("text", "card declined")
            }, ToolCallOutcome.Failed to "card declined"),
            Triple(false, buildJsonObject {
                put("v", 1)
                put("outcome", "rejected")
                put("text", "refused by finance")
            }, ToolCallOutcome.Rejected to "refused by finance"),
            Triple(true, buildJsonObject {
                put("v", buildJsonObject { put("major", 1) })
                put("text", "bank reference r-7")
            }, ToolCallOutcome.Completed to """{"v":{"major":1},"text":"bank reference r-7"}"""),
            Triple(false, buildJsonObject {
                put("v", 1)
                put("outcome", JsonArray(listOf(JsonPrimitive("completed"))))
                put("text", buildJsonObject { put("code", 7) })
            }, ToolCallOutcome.Failed to """{"v":1,"outcome":["completed"],"text":{"code":7}}"""),
            Triple(true, JsonArray(listOf(JsonPrimitive("r-8"))), ToolCallOutcome.Completed to """["r-8"]"""),
            Triple(false, JsonPrimitive("bank timeout"), ToolCallOutcome.Failed to "bank timeout"),
        )
        cases.forEachIndexed { index, (completed, payload, expected) ->
            val runId = "refund-recorded-$index"
            var version = store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
            version = store.startStep(runId, step, JsonObject(emptyMap()), version)
            if (completed) store.completeStep(runId, step, payload, version) else store.failStep(runId, step, payload, version)

            val done = assertIs<ApprovalCall.Done>(refund(runId), "payload $payload")

            assertEquals(expected, done.result.outcome to done.result.text, "payload $payload")
            assertEquals(expected.first != ToolCallOutcome.Completed, done.result.isError, "payload $payload")
        }
        assertEquals(emptyList(), refunds.toList())
    }

    private companion object {
        const val RUN = "refund-1"
    }
}
