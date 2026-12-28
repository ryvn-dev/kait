@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.recovery

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recoverTurns
import kotlinx.serialization.Serializable

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

/** What the bank says of one key: the [answer] it gave, or none, and then [closed] once no request under the key can still arrive. */
class RefundState(val answer: String?, val closed: Boolean)

/** Your client of the bank. */
interface Bank {
    suspend fun refund(order: String, cents: Long, key: String): String

    suspend fun find(key: String): RefundState
}

fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<Staff>(model) {
    executionStore = store
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
        ) { refund, _, key -> bank.refund(refund.order, refund.cents, key) }
    }
}

/** One pass over the store, whose turns are all [agent]'s. */
suspend fun finishStoppedTurns(agent: Agent<Staff>, store: ExecutionStore, bank: Bank): List<RecoveredTurn> {
    val found = agent.recoverTurns(evenWithChangedAgent = true) { owner -> Staff(owner!!.principal) }
    for (write in found.filterIsInstance<RecoveredTurn.NeedsAPerson>().flatMap { it.openWrites }) {
        val refund = bank.find(write.idempotencyKey!!)
        if (refund.answer != null) store.reconcileCompleted(write.runId, write.step, refund.answer, by = "recovery job")
        else if (refund.closed) store.reconcileFailed(write.runId, write.step, "The bank made no refund.", by = "recovery job")
    }
    return found
}
