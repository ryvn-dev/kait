@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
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
data class Payout(val id: String)

/** What the application needs of the payment provider; in production a client of it, in a test the stand-in. */
interface Bank {
    suspend fun pay(key: String): String

    suspend fun find(key: String): String?
}

// region application
class Payouts(private val store: ExecutionStore, private val bank: Bank, chatModel: ChatModel) {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    private val agent = createAgent {
        model = chatModel
        executionStore = store
        tools {
            writeTool<Payout>(
                "pay",
                "Pays a payout.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { payout, _ -> "pay-${payout.id}" },
                approval = requireApproval(
                    principal = { _, _ -> "shop" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy == "ann" },
                    expiresIn = 1.hours,
                ),
            ) { _, _, key -> bank.pay(key) } // an exception passes through: the outcome is unknown
        }
    }

    suspend fun request(id: String) {
        if (store.loadRun(id) == null) agent.start("Pay $id.", runId = id, owner = owner)
    }

    suspend fun approve(id: String, by: String): String {
        val asked = agent.pendingApprovals(id, owner)
        if (asked.isNotEmpty()) agent.resume(id, owner, *asked.map { ApprovalDecision.approve(it.approvalId, by) }.toTypedArray())
        return if (store.loadRun(id)?.steps.orEmpty().any { it is StepRecord.Completed }) "paid" else "not paid"
    }
    // endregion

    // region recover
    /** Runs when a process starts and on a timer. It throws while a payment is open whose outcome is unknown. */
    suspend fun recover() {
        val open = store.listResumableRuns(limit = 100).filterNot { goOn(it.runId) }.map { it.runId }
        check(open.isEmpty()) { "outcome still unknown: $open" }
    }

    /** Resumes run [id]; false when it has a write that must stay open for now. */
    private suspend fun goOn(id: String): Boolean {
        while (true) {
            try {
                agent.resume(id, owner)
                return true
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.StepRunning) return false // another process has the run or the write
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown) throw e
                if (e.startedHere) return false // sent just now: the store takes its end only once the lease of the write is over
                val step = e.step ?: throw e
                val settled = !mayStillLand(e) // look at the time before you ask the bank
                val answer = bank.find("pay-$id")
                when {
                    answer != null -> store.reconcileCompleted(id, step, answer)
                    settled -> store.reconcileFailed(id, step, "not paid")
                    else -> return false // "not found" is no answer yet
                }
            }
        }
    }

    /** Whether the payment can still be made. This bank makes one within a minute of the request, or never. */
    private suspend fun mayStillLand(e: ExecutionConflictException): Boolean {
        val sentBefore = e.leaseUntil ?: return true
        return store.now() < sentBefore.plusSeconds(60)
    }
    // endregion
}
