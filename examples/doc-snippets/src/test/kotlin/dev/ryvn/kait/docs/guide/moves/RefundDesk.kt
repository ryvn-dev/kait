@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.moves

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.days

// region application
@Serializable
class Refund(val order: String, val amount: Int)

/** The payment provider, as the desk sees it. */
fun interface Payments {
    suspend fun payBack(key: String, order: String, amount: Int): String
}

/** Pays money back on orders: up to 100 on one order by itself, and with ann's approval above that. */
class RefundDesk(model: ChatModel, private val store: ExecutionStore, private val payments: Payments) {
    private val owner = TurnOwner(principal = "desk", tenant = "shop")

    private val agent = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Pays money back on an order",
                allow = { refund, _ -> if (refund.amount > 0) ToolDecision.Allow else ToolDecision.Deny("Name an amount above 0.") },
                repeat = WriteRepeat.NewWrite,
                approval = requireApproval(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "shop" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" },
                    expiresIn = 30.days,
                    onlyWhen = { _, _ -> false }, // the limit below decides when a person is asked
                ),
                limits = listOf(
                    limitTotal(max = 100, key = { refund, _ -> "refunds/${refund.order}" }, amount = { refund, _ -> refund.amount.toLong() }),
                ),
            ) { refund, _, key -> payments.payBack(key, refund.order, refund.amount) }
        }
    }

    /** A customer's request; the same [requestId] again goes on with the same run. */
    suspend fun ask(requestId: String, text: String): String {
        val run = store.loadRun(requestId)?.run
        val turn = when {
            run == null -> agent.start(text, runId = requestId, owner = owner)
            run.status == RunStatus.Finished -> return "This request is closed."
            else -> agent.resume(requestId, owner)
        }
        return if (turn is Turn.AwaitingApproval) "This waits for ann." else "Done."
    }

    /** ann decides every refund that waits for her. */
    suspend fun decide(approve: Boolean, by: String, note: String = "No.") {
        for (run in store.listResumableRuns(limit = 100).filter { it.status == RunStatus.Waiting }) {
            val decisions = agent.pendingApprovals(run.runId, owner).map {
                if (approve) ApprovalDecision.approve(it.approvalId, by) else ApprovalDecision.reject(it.approvalId, by, "Rejected.", note)
            }
            agent.resume(run.runId, owner, *decisions.toTypedArray())
        }
    }
}
// endregion

/** The same desk with the limit asked for each call by itself, as the page's counterexample has it. */
class RefundDeskByCall(model: ChatModel, private val store: ExecutionStore, private val payments: Payments) {
    private val owner = TurnOwner(principal = "desk", tenant = "shop")

    private val agent = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Pays money back on an order",
                allow = { refund, _ -> if (refund.amount > 0) ToolDecision.Allow else ToolDecision.Deny("Name an amount above 0.") },
                repeat = WriteRepeat.NewWrite,
                approval = requireApproval(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "shop" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" },
                    expiresIn = 30.days,
                    onlyWhen = { refund, _ -> refund.amount > 100 },
                ),
            ) { refund, _, key -> payments.payBack(key, refund.order, refund.amount) }
        }
    }

    suspend fun ask(requestId: String, text: String): String {
        val run = store.loadRun(requestId)?.run
        val turn = when {
            run == null -> agent.start(text, runId = requestId, owner = owner)
            run.status == RunStatus.Finished -> return "This request is closed."
            else -> agent.resume(requestId, owner)
        }
        return if (turn is Turn.AwaitingApproval) "This waits for ann." else "Done."
    }
}

/** A desk without a limit whose key is made of the order and the amount, so the payment provider drops a repeated refund. */
class RefundDeskByKey(model: ChatModel, private val store: ExecutionStore, private val payments: Payments) {
    private val owner = TurnOwner(principal = "desk", tenant = "shop")

    private val agent = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Pays money back on an order",
                allow = { refund, _ -> if (refund.amount > 0) ToolDecision.Allow else ToolDecision.Deny("Name an amount above 0.") },
                idempotencyKey = { refund, _ -> "refund-${refund.order}-${refund.amount}" },
            ) { refund, _, key -> payments.payBack(key, refund.order, refund.amount) }
        }
    }

    suspend fun ask(requestId: String, text: String): String {
        if (store.loadRun(requestId) != null) return "This request is closed."
        agent.start(text, runId = requestId, owner = owner)
        return "Done."
    }
}
