@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.hours

@Serializable
internal class Refund(val order: String, val amount: Int)

/**
 * A small application whose limit is checked for each call: a refund over 100 needs a person, so a model that splits a
 * larger one into [parts] gets past the limit, unless the rule [counts] the refunds before it. Its keys and its recovery
 * are right, so no built-in rule is broken.
 */
internal class Refunds(
    private val store: ExecutionStore,
    private val system: CountingSystem,
    private vararg val parts: Int,
    private val counts: Boolean = false,
) {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    private val agent = createAgent {
        model = FakeModel.byRound(
            FakeStep.toolCalls(*parts.map { FakeStep.toolCall("refund", """{"order":"o1","amount":$it}""") }.toTypedArray()),
            FakeStep.reply("Refunded."),
        )
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Refunds an order, or a part of it",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund-${refund.order}-${refund.amount}" },
                approval = if (counts) {
                    requireApproval(
                        principal = { _, _ -> "shop" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" },
                        expiresIn = 1.hours,
                        because = { refund, earlier -> "${(earlier + refund).sumOf { it.amount }} in total" },
                        onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.amount } > 100 },
                    )
                } else {
                    requireApproval(
                        principal = { _, _ -> "shop" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" },
                        expiresIn = 1.hours,
                        onlyWhen = { refund, _ -> refund.amount > 100 },
                    )
                },
            ) { _, _, key -> system.act(key, "refunded") }
        }
    }

    suspend fun refund(order: String): Unit = goOn(order)

    /** Says yes to every refund of [order] that waits for a person, and goes on with one that stopped after the yes. */
    suspend fun approve(order: String) {
        if (store.loadRun(order)?.run?.status != RunStatus.Waiting) return goOn(order)
        goOn(order, *agent.pendingApprovals(order, owner).map { ApprovalDecision.approve(it.approvalId, by = "ann") }.toTypedArray())
    }

    private suspend fun goOn(order: String, vararg decisions: ApprovalDecision) {
        while (true) {
            try {
                if (store.loadRun(order) == null) agent.start("Refund $order.", runId = order, owner = owner) else agent.resume(order, owner, *decisions)
                return
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.RunFinished) return
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
                val step = e.step!!
                val answer = system.find("refund-$order-${parts[step.id.substringAfterLast(':').toInt()]}")
                if (answer != null) store.reconcileCompleted(order, step, answer) else store.reconcileFailed(order, step, "not refunded")
            }
        }
    }
}
