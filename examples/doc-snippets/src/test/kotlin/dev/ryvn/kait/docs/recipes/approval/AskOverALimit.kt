@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.approval

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlin.time.Duration.Companion.minutes

fun refundAgentWithALimit(model: ChatModel) = createAgent<Staff>(model) {
    executionStore = InMemoryExecutionStore()
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { refund, _ -> if (refund.cents > 0) ToolDecision.Allow else ToolDecision.Deny("There is nothing to refund.") },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
            // region over-a-limit
            approval = requireApproval(
                principal = { _, staff -> staff.user },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "refund-policy@7" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
                because = { refund, earlier -> "Refunds in this turn come to ${(earlier + refund).sumOf { it.cents }} cents." },
                onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.cents } > 10_000 },
            ),
            // endregion
        ) { refund, _, key -> "refunded ${refund.cents} of ${refund.order} ($key)" }
    }
}
