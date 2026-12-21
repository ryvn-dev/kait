@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.approval

import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

@Serializable
data class Refund(val orderId: String, val amount: Int)

class Session(val user: String, val canRefund: Boolean)

fun issueRefund(refund: Refund, idempotencyKey: String): String = "refunded ${refund.orderId} ($idempotencyKey)"

fun askApprover(approvalId: String) = println("approve $approvalId")

suspend fun refundAfterApproval(chatModel: ChatModel, dataSource: DataSource, session: Session) {
    // region approval
    val store = JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql)
    val agent = createAgent<Session> {
        model = chatModel
        tools {
            writeTool<Refund>(
                "refund",
                "Refund an order",
                allow = { _, session ->
                    if (session.canRefund) ToolDecision.Allow else ToolDecision.Deny("no refund authority")
                },
                idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
            ) { refund, _, idempotencyKey -> issueRefund(refund, idempotencyKey) }
        }
    }

    // The first process and every process that resumes "refund-o-1" run the same code.
    val call = agent.runScope(store, "refund-o-1", session) {
        callAfterApproval(
            id = "refund",
            version = 1,
            toolName = "refund",
            arguments = buildJsonObject {
                put("orderId", "o-1")
                put("amount", 40)
            },
            principal = session.user,
            tenant = "acme",
            domainVersion = "order-o-1@3",
            expiresAt = Instant.now().plus(Duration.ofHours(1)),
        )
    }
    when (call) {
        is ApprovalCall.Waiting -> askApprover(call.approval.approvalId)
        is ApprovalCall.Done -> println(call.result.text)
    }
    // endregion
}
