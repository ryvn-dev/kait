@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.moves.vouchers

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
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.days

@Serializable
data class Voucher(val voucher: String, val customer: String, val amount: Int)

/** The vouchers the desk knows as given, and those it sent whose end it does not know yet, each with its request. */
class VoucherBooks {
    val given: MutableMap<String, String> = ConcurrentHashMap()
    val sent: MutableMap<String, String> = ConcurrentHashMap()
}

/** Gives customers vouchers, each once, and asks a person for what goes over a customer's total in all requests. */
class VoucherDesk(
    model: ChatModel,
    private val store: ExecutionStore,
    private val system: CountingSystem,
    private val books: VoucherBooks,
) {
    private val agent = createAgent<String> {
        this.model = model
        executionStore = store
        tools {
            writeTool<Voucher>(
                "give",
                "Gives a customer a voucher",
                allow = { gift, _ ->
                    when {
                        !isName(gift.voucher) || !isName(gift.customer) || gift.amount < 1 ->
                            ToolDecision.Deny("Name the voucher, the customer and an amount of 1 or more.")
                        gift.voucher in books.given || gift.voucher in books.sent -> ToolDecision.Deny(TAKEN)
                        else -> ToolDecision.Allow
                    }
                },
                idempotencyKey = { gift, _ -> "voucher-${gift.voucher}" },
                approval = requireApproval(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "shop" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == APPROVER },
                    expiresIn = 30.days,
                    onlyWhen = { _, _ -> false },
                ),
                limits = listOf(
                    limitTotal(max = 50, key = { gift, _ -> "vouchers/${gift.customer}" }, amount = { gift, _ -> gift.amount.toLong() }),
                ),
            ) { gift, requestId, key -> give(gift, requestId, key) }
        }
    }

    /** Notes the voucher before it is sent, so that no other call sends it while its end is not known. */
    private suspend fun give(gift: Voucher, requestId: String, key: String): String {
        if (gift.voucher in books.given || books.sent.putIfAbsent(gift.voucher, requestId) != null) throw ToolException("give", TAKEN)
        val answer = try {
            system.act(key, "${gift.voucher} of ${gift.amount} for ${gift.customer}")
        } catch (e: ToolException) {
            books.sent.remove(gift.voucher) // A refusal: nothing was given.
            throw e
        }
        books.given[gift.voucher] = answer
        books.sent.remove(gift.voucher)
        return answer
    }

    private fun isName(text: String): Boolean =
        text.isNotBlank() && text == text.trim() && text.length <= 100 && text.none { it.isISOControl() }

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
     * Records what the voucher system says of the open write [step]. What it does not hold counts as not done only once the write
     * is [over]; until then the write stays open, and this is false.
     */
    private suspend fun settle(requestId: String, step: StepKey, over: Boolean): Boolean {
        val key = store.loadRun(requestId)!!.toolWrites().first { it.step == step }.idempotencyKey!!
        val voucher = key.removePrefix("voucher-")
        val answer = if (books.sent[voucher] == requestId) system.find(key) else null
        if (answer != null) {
            books.given[voucher] = answer
            store.reconcileCompleted(requestId, step, answer)
        } else if (over) {
            store.reconcileFailed(requestId, step, "The voucher was not given.")
        }
        if (answer != null || over) books.sent.remove(voucher, requestId)
        return answer != null || over
    }

    private suspend fun answer(requestId: String, turn: Turn?): String {
        val done = store.loadRun(requestId)?.toolWrites().orEmpty().filter { it.outcome == ToolCallOutcome.Completed }
        val made = if (done.isEmpty()) "Nothing was given." else "Given: ${done.joinToString { it.content?.text.orEmpty() }}."
        return when (turn) {
            is Turn.Stopped -> "The request was stopped. $made"
            is Turn.AwaitingApproval -> "The request waits for $APPROVER. $made"
            else -> made
        }
    }

    private companion object {
        const val APPROVER = "ann"
        const val REJECTED = "The approver said no. Do not ask for it again."
        const val TAKEN = "This voucher was given already, or is being given."
        val owner = TurnOwner(principal = "desk", tenant = "shop")
        val open = setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepOutcomeUnknown)
    }
}
