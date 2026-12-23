@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.approval

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

fun refundAgent(model: ChatModel) = createAgent<Staff>(model) {
    executionStore = InMemoryExecutionStore()
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { refund, _ ->
                if (refund.cents > 0) ToolDecision.Allow
                else ToolDecision.Deny("There is nothing to refund.")
            },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
            approval = requireApproval(
                principal = { _, staff -> staff.user },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "refund-policy@7" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
            ),
        ) { refund, _, key -> "refunded ${refund.cents} of ${refund.order} ($key)" }
    }
}

suspend fun answer(
    model: ChatModel,
    message: String,
    isApproved: (toolCall: String) -> Boolean,
): String {
    val agent = refundAgent(model)
    val staff = Staff("ryvn")
    val owner = TurnOwner(principal = staff.user, tenant = "acme")
    var turn = agent.start(message, context = staff, runId = "case-42", owner = owner)
    while (turn is Turn.AwaitingApproval) {
        val decisions = turn.approvals.map { call ->
            val yes = isApproved("${call.toolName} ${call.arguments}")
            if (yes) ApprovalDecision.approve(call.approvalId, by = "manager-ann")
            else ApprovalDecision.reject(call.approvalId, "manager-ann", "Not this one.")
        }
        turn = agent.resume("case-42", staff, owner, *decisions.toTypedArray())
    }
    return (turn as Turn.Completed).result.text
}

suspend fun main() {
    val model = openAi("gpt-6-luna", reasoningEffort = "none")
    val text = answer(model, "Refund 60.00 of order-1") { toolCall ->
        print("$toolCall: approve? (y/n) ")
        readln() == "y"
    }
    println(text)
}
