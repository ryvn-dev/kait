@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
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
import kotlin.time.Duration.Companion.hours

@Serializable
data class Refund(val orderId: String, val amount: Int)

class Session(val user: String, val canRefund: Boolean)

val refunds: MutableList<String> = mutableListOf()

fun issueRefund(refund: Refund, idempotencyKey: String): String {
    refunds += idempotencyKey
    return "refunded ${refund.orderId} ($idempotencyKey)"
}

/** The version of the order as an approver sees it; it changes whenever the order does. */
fun orderVersion(orderId: String): String = "order-$orderId@3"

fun askApprover(approvalId: String) = println("approve $approvalId")

fun askSomebodyToSettle(step: StepKey, key: String) = println("settle ${step.id}: look for $key")

suspend fun refundAfterApproval(chatModel: ChatModel, dataSource: DataSource, session: Session): Agent<Session> {
    // region approval
    val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite) // PostgreSql when several hosts share it
    val managers: suspend (ApprovalRecord, String) -> Boolean = { _, decidedBy -> decidedBy.startsWith("manager-") }
    val agent = createAgent<Session> {
        model = chatModel
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Refund an order",
                allow = { _, session ->
                    if (session.canRefund) ToolDecision.Allow else ToolDecision.Deny("no refund authority")
                },
                // One refund per order. If an order can have several, the key needs the refund's own id too.
                idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
                // Without this, a model that calls the tool in a turn or in `invoke` runs it with no approval.
                approval = requireApproval(
                    principal = { _, session -> session.user },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { refund, _ -> orderVersion(refund.orderId) },
                    approvers = managers,
                    expiresIn = 1.hours,
                ),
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
            domainVersion = orderVersion("o-1"),
            expiresAt = Instant.now().plus(Duration.ofHours(1)),
            approvers = managers,
        )
    }
    when (call) {
        is ApprovalCall.Waiting -> askApprover(call.approval.approvalId)
        is ApprovalCall.Done ->
            if (call.result.outcome == ToolCallOutcome.Completed) println(call.result.text) else println("not refunded: ${call.result.text}")
        // The refund may have been made. Do not retry it: tell the person, and have somebody ask the other system by the key.
        is ApprovalCall.Unknown -> {
            println("We are checking whether your refund went through.")
            askSomebodyToSettle(call.step, call.unknown.key)
        }
    }
    // endregion
    return agent
}
