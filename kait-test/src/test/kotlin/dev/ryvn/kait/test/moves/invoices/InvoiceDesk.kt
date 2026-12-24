@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.moves.invoices

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.CountingSystem
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.days

@Serializable
data class Payment(val invoice: String, val amount: Int)

/** The invoices the desk knows as paid, and the keys of the payments it sent whose end it does not know yet. */
class InvoiceBooks {
    val paid: MutableSet<String> = linkedSetOf()
    val sent: MutableSet<String> = linkedSetOf()
}

/**
 * Pays suppliers' invoices through the bank, with a person's approval above the limit. A payment whose answer was lost is
 * settled only when its own request is asked again: another request does not look for it.
 */
class InvoiceDesk(
    model: ChatModel,
    private val store: ExecutionStore,
    private val system: CountingSystem,
    private val books: InvoiceBooks,
) {
    private val agent = createAgent<String> {
        this.model = model
        executionStore = store
        tools {
            writeTool<Payment>(
                "pay",
                "Pays a supplier's invoice through the bank",
                allow = { payment, requestId ->
                    when {
                        payment.invoice.isBlank() || payment.amount < 1 -> ToolDecision.Deny("Name the invoice and an amount of 1 or more.")
                        payment.invoice in books.paid -> ToolDecision.Deny("This invoice is paid already.")
                        keyOf(requestId, payment.invoice) in books.sent -> ToolDecision.Deny("This payment was sent already.")
                        else -> ToolDecision.Allow
                    }
                },
                idempotencyKey = { payment, requestId -> keyOf(requestId, payment.invoice) },
                approval = requireApproval(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "shop" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == APPROVER },
                    expiresIn = 30.days,
                    onlyWhen = { payment, _ -> payment.amount > 1000 },
                ),
            ) { payment, _, key -> pay(payment, key) }
        }
    }

    private suspend fun pay(payment: Payment, key: String): String {
        books.sent += key
        val answer = try {
            system.act(key, "${payment.amount} for ${payment.invoice}")
        } catch (e: ToolException) {
            books.sent -= key // A refusal: nothing was paid.
            throw e
        }
        books.paid += payment.invoice
        books.sent -= key
        return answer
    }

    private fun keyOf(requestId: String, invoice: String): String = "pay-$requestId-$invoice"

    suspend fun ask(requestId: String, text: String): String = goOn(requestId, text)

    /** Decides every call that waits for a person, in all requests, and goes on with their runs. */
    suspend fun decide(approve: Boolean, by: String, note: String? = null): String {
        if (by != APPROVER) return "Only $APPROVER decides here. Nothing was changed."
        val waiting = store.listResumableRuns(limit = 1000).filter { it.status == RunStatus.Waiting }
            .associate { it.runId to agent.pendingApprovals(it.runId, owner) }.filterValues { it.isNotEmpty() }
        if (waiting.isEmpty()) return "Nothing waits for a person."
        val open = mutableListOf<ExecutionConflictException>()
        for ((requestId, calls) in waiting) {
            try {
                goOn(requestId, "", *calls.map { decision(it, approve, by, note?.ifBlank { null }) }.toTypedArray())
            } catch (e: ExecutionConflictException) {
                open += e // The other requests are decided all the same.
            }
        }
        open.firstOrNull()?.let { throw it }
        return "${if (approve) "Approved" else "Rejected"}: ${waiting.keys.joinToString()}."
    }

    private fun decision(call: PendingApproval, approve: Boolean, by: String, note: String?): ApprovalDecision = when {
        approve -> if (note == null) ApprovalDecision.approve(call.approvalId, by) else ApprovalDecision.approve(call.approvalId, by, note)
        note == null -> ApprovalDecision.reject(call.approvalId, by, REJECTED)
        else -> ApprovalDecision.reject(call.approvalId, by, REJECTED, note)
    }

    /** Starts the run of [requestId] or goes on with it; a write that an earlier call left open is settled first. */
    private suspend fun goOn(requestId: String, text: String, vararg decisions: ApprovalDecision): String {
        while (true) {
            try {
                val turn = if (store.loadRun(requestId) == null) {
                    agent.start(text, context = requestId, runId = requestId, owner = owner)
                } else {
                    agent.resume(requestId, requestId, owner, *decisions)
                }
                return answer(requestId, turn)
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.RunFinished) return answer(requestId, null)
                val step = e.step.takeIf { !e.startedHere && e.reason in open } ?: throw e
                if (!settle(requestId, step, over = e.reason == ExecutionConflictReason.StepOutcomeUnknown)) throw e
            }
        }
    }

    /**
     * Records what the bank says of the open write [step]. What it does not hold counts as not done only once the write
     * is [over]; until then the write stays open, and this is false.
     */
    private suspend fun settle(requestId: String, step: StepKey, over: Boolean): Boolean {
        val key = store.loadRun(requestId)!!.toolWrites().first { it.step == step }.idempotencyKey!!
        val answer = system.find(key)
        if (answer != null) {
            books.paid += key.removePrefix(keyOf(requestId, ""))
            store.reconcileCompleted(requestId, step, answer)
        } else if (over) {
            store.reconcileFailed(requestId, step, "The invoice was not paid.")
        }
        if (answer != null || over) books.sent -= key
        return answer != null || over
    }

    private suspend fun answer(requestId: String, turn: Turn?): String {
        val done = store.loadRun(requestId)?.toolWrites().orEmpty().filter { it.outcome == ToolCallOutcome.Completed }
        val made = if (done.isEmpty()) "Nothing was paid." else "Paid: ${done.joinToString { it.content?.text.orEmpty() }}."
        return when (turn) {
            is Turn.Stopped -> "The request was stopped. $made"
            is Turn.AwaitingApproval -> "The request waits for $APPROVER. $made"
            else -> made
        }
    }

    private companion object {
        const val APPROVER = "ann"
        const val REJECTED = "The approver said no. Do not ask for it again."
        val owner = TurnOwner(principal = "desk", tenant = "shop")
        val open = setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepOutcomeUnknown)
    }
}
