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

class Staff(val user: String)

suspend fun bookAfterApproval(chatModel: ChatModel, staff: Staff): String {
    // region turn-approval
    val agent = createAgent<Staff> {
        model = chatModel
        executionStore = InMemoryExecutionStore() // a JdbcExecutionStore to resume in another process
        tools {
            writeTool<HotelBooking>(
                "book_hotel",
                "Books the hotel.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { booking, staff -> "book:${staff.user}:${booking.hotel}:${booking.nights}" },
                approval = requireApproval(
                    principal = { _, staff -> staff.user },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "rate-card@7" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
            ) { booking, _, key -> "booked ${booking.hotel} for ${booking.nights} nights ($key)" }
        }
    }

    // Kait authenticates no one: the owner and `by` come from your authenticated session, never a request body.
    val owner = TurnOwner(principal = staff.user, tenant = "acme")
    var turn = agent.start("Book the Grand for two nights", context = staff, runId = "order-42", owner = owner)
    if (turn is Turn.AwaitingApproval) {
        // Show turn.approvals to a manager; later, in any process with the same store:
        val approval = turn.approvals.single()
        turn = agent.resume("order-42", staff, owner, ApprovalDecision.approve(approval.approvalId, by = "manager-ann"))
    }
    val answer = (turn as Turn.Completed).result.text
    // endregion
    return answer
}
