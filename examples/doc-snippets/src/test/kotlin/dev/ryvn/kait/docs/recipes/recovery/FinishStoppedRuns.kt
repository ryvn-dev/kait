@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.recovery

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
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
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

/** Your client of the bank. */
interface Bank {
    suspend fun refund(order: String, cents: Long, key: String): String

    /** The answer the bank gave for [key], or null when it made no refund under it. */
    suspend fun find(key: String): String?
}

/** Your own table, one row for each run, written before the call of `start`: run id, user, time of the last call. */
interface Cases {
    /**
     * The user of run [runId], when its last call is older than [idleFor]; null otherwise. It sets the time in the same
     * statement, so of two jobs one gets the run:
     * `UPDATE cases SET last_call = now() WHERE run_id = ? AND last_call < now() - ? RETURNING staff_user`
     */
    suspend fun claim(runId: String, idleFor: Duration): String?
}

fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<Staff>(model) {
    executionStore = store
    timeout = 2.minutes // no call of start or resume works longer than this
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
        ) { refund, _, key -> bank.refund(refund.order, refund.cents, key) }
    }
}

class StoppedRuns(
    private val agent: Agent<Staff>,
    private val store: ExecutionStore,
    private val cases: Cases,
    private val bank: Bank,
) {
    /** One pass over the store. Returns the runs it could not finish, each with the reason. */
    suspend fun finishAll(): Map<String, Exception> {
        val left = mutableMapOf<String, Exception>()
        var after: String? = null
        while (true) {
            val page = store.listResumableRuns(limit = 100, afterRunId = after)
            for (run in page) {
                if (run.status != RunStatus.Running) continue // it waits for a person
                val user = cases.claim(run.runId, idleFor = 5.minutes) ?: continue
                try {
                    finish(run.runId, user)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    left[run.runId] = e
                }
            }
            after = page.lastOrNull()?.runId ?: return left
        }
    }

    private suspend fun finish(runId: String, user: String) {
        while (true) {
            try {
                agent.resume(runId, context = Staff(user), owner = TurnOwner(principal = user, tenant = "acme"))
                return
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || !reconcile(e)) throw e
            }
        }
    }

    /** Records what became of the write [e] names; false while nobody can know. */
    private suspend fun reconcile(e: ExecutionConflictException): Boolean {
        val write = store.loadRun(e.runId)?.toolWrites()?.find { it.step == e.step } ?: return false
        val key = write.idempotencyKey ?: return false
        // This bank makes a refund within a minute of the request, or never. Look at the time before you ask.
        val sentBefore = e.leaseUntil
        val settled = !e.startedHere && sentBefore != null && store.now() > sentBefore.plusSeconds(60)
        val answer = bank.find(key)
        when {
            answer != null -> store.reconcileCompleted(e.runId, write.step, answer)
            settled -> store.reconcileFailed(e.runId, write.step, "The bank made no refund.")
            else -> return false
        }
        return true
    }
}
