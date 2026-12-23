@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes

@Serializable
data class HotelBooking(val hotel: String, val nights: Int)

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

suspend fun refundAfterApproval(chatModel: ChatModel, staff: Staff): String {
    // region turn-approval
    val agent = createAgent<Staff> {
        model = chatModel
        executionStore = InMemoryExecutionStore() // a JdbcExecutionStore to resume in another process
        tools {
            writeTool<Refund>(
                "refund",
                "Refunds an order, in cents.",
                allow = { refund, _ ->
                    if (refund.cents in 1..100_000) ToolDecision.Allow else ToolDecision.Deny("A refund is 1 to 100000 cents.")
                },
                idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
                approval = requireApproval(
                    principal = { _, staff -> staff.user },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "refund-policy@7" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                    because = { refund, earlier -> "Refunds in this turn come to ${(earlier + refund).sumOf { it.cents }} cents." },
                    onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.cents } > 10_000 },
                ),
            ) { refund, _, key -> "refunded ${refund.cents} cents of ${refund.order} ($key)" }
        }
    }

    // Kait authenticates no one: the owner and `by` come from your authenticated session, never a request body.
    val owner = TurnOwner(principal = staff.user, tenant = "acme")
    var turn = agent.start("Refund 60.00 of order-1 and of order-2", context = staff, runId = "case-42", owner = owner)
    if (turn is Turn.AwaitingApproval) {
        // Show a manager each approval's arguments and `because`; later, in any process with the same store:
        val approval = turn.approvals.single()
        turn = agent.resume("case-42", staff, owner, ApprovalDecision.approve(approval.approvalId, by = "manager-ann"))
    }
    val answer = (turn as Turn.Completed).result.text
    // endregion
    return answer
}
