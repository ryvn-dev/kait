@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class RefundInput(val orderId: String)

private data class Staff(val principal: String, val canRefund: Boolean)

private class Session(val principal: String, val bearerToken: String)

class RevokedAuthorityTest {

    private fun refund(orderId: String) =
        FakeStep.toolCall("refund", buildJsonObject { put("orderId", orderId) })

    @Test
    fun `the allow check runs at every call, so authority revoked between turns denies the next sensitive call`() = runTest {
        val refunds = CopyOnWriteArrayList<String>()
        val agent = createAgent<Staff> {
            model = FakeModel.ofSteps(
                refund("o-1"), FakeStep.reply("refunded"),
                refund("o-2"), FakeStep.reply("not refunded"),
            )
            maxRetries = 0
            checkpointer = InMemoryCheckpointer()
            tools {
                writeTool<RefundInput>(
                    "refund",
                    "Refund an order",
                    allow = { _, staff ->
                        if (staff.canRefund) ToolDecision.Allow else ToolDecision.Deny("refund authority revoked")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { input, _, _ ->
                    refunds += input.orderId
                    "refunded"
                }
            }
        }

        agent.invoke("Refund o-1.", Staff("alice", canRefund = true), "c1")
        agent.invoke("Refund o-2.", Staff("alice", canRefund = false), "c1")

        assertEquals(listOf("o-1"), refunds.toList())
    }

    @Test
    fun `a resumed run cannot reuse authority revoked while it was waiting`() = runTest {
        val refunds = CopyOnWriteArrayList<String>()
        val mayRefund = ConcurrentHashMap(mapOf("alice" to true))
        val clock = TestClock(at("09:00"))
        val store = InMemoryExecutionStore(clock = clock)
        fun process() = createAgent<Session> {
            model = FakeModel.ofSteps()
            this.clock = clock
            tools {
                writeTool<RefundInput>(
                    "refund",
                    "Refund an order",
                    allow = { _, session ->
                        if (mayRefund[session.principal] == true) ToolDecision.Allow
                        else ToolDecision.Deny("refund authority revoked")
                    },
                    idempotencyKey = RepeatIsNewWrite,
                ) { input, _, _ ->
                    refunds += input.orderId
                    "refunded"
                }
            }
        }
        suspend fun KaitRunScope<Session>.refundAfterApproval(session: Session) = callAfterApproval(
            id = "refund", version = 1, toolName = "refund",
            arguments = buildJsonObject { put("orderId", "o-1") },
            principal = session.principal, tenant = "acme", domainVersion = "order-o-1@1",
            expiresAt = at("10:00"),
        )

        val before = Session("alice", "bearer-before-restart")
        val waiting = process().runScope(store, RUN, before) { refundAfterApproval(before) }
        assertIs<ApprovalCall.Waiting>(waiting)
        store.decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        mayRefund["alice"] = false

        val after = Session("alice", "bearer-after-restart")
        val (resumed, childCall, childApproval) = process().runScope(store, RUN, after) {
            Triple(
                refundAfterApproval(after),
                childScope { tools.call(ToolCall("refund-1", "refund", buildJsonObject { put("orderId", "o-1") }), step = 0, index = 0) },
                childScope { refundAfterApproval(after) },
            )
        }

        assertIs<ApprovalCall.Done>(resumed)
        assertEquals(ToolCallOutcome.Rejected, resumed.result.outcome)
        assertTrue("refund authority revoked" in resumed.result.text, resumed.result.text)
        assertEquals(ToolCallOutcome.Rejected, childCall.outcome)
        assertIs<ApprovalCall.Done>(childApproval)
        assertEquals(ToolCallOutcome.Rejected, childApproval.result.outcome)
        val stored = store.loadRun(RUN)!!
        assertEquals("alice", stored.approvalRecord(waiting.approval.approvalId)!!.binding.principal)
        assertNull(stored.stepRecord(StepKey("refund", 1)))
        val persisted = listOf(stored.run.state.toString()) +
            stored.steps.map { "${it.intent}" } +
            stored.approvals.flatMap { record ->
                with(record.binding) { listOf(runId, step.id, toolName, argumentsHash, principal, tenant, domainVersion) } +
                    listOfNotNull(record.decidedBy)
            }
        assertFalse(persisted.any { "bearer-" in it }, persisted.toString())
        assertEquals(emptyList(), refunds.toList())
    }

    private companion object {
        const val RUN = "refund-run"
    }
}
