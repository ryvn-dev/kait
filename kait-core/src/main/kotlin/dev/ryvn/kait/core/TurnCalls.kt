@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.Tool
import dev.ryvn.kait.TurnOwner
import kotlinx.coroutines.currentCoroutineContext

/**
 * The turns kept in [executionStore], runs that can pause for a person: [startTurn] creates one, and [resumeTurn]
 * loads a paused one through [turnApprovals], checks that it resumes only as it paused and records the decisions passed.
 */
internal class TurnCalls<C>(
    private val executionStore: ExecutionStore?,
    private val checkpointer: Checkpointer?,
    private val toolsByName: Map<String, Tool>,
    private val turnApprovals: TurnApprovals,
) {
    /** Creates run [runId] in the execution store for a new turn; a run id used before is a store conflict. */
    suspend fun startTurn(
        message: String,
        conversationId: String?,
        runId: String,
        owner: TurnOwner?,
        call: String,
    ): TurnSession {
        require(runId.isNotBlank()) {
            "$call needs a non-blank runId: pass a stable id for the turn, such as one derived from the request, to resume it by."
        }
        val store = executionStore ?: throw noTurnStore(call)
        // Only the runtime starts a child run, from its parent's call: a public call never names one.
        if (isChildRunId(runId)) throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        if (owner == null && toolsByName.values.any { it.approval != null }) {
            throw KaitConfigurationException(
                "KAIT-E222",
                "$call needs the turn's owner, because this agent has a tool declared with requireApproval, so " +
                    "nothing ran. Pass owner = TurnOwner(principal, tenant) built from the authenticated session (never " +
                    "from a request body); resume then continues the turn only for the same owner.",
            )
        }
        if (conversationId != null && checkpointer == null) {
            throw KaitConfigurationException(
                "KAIT-E210",
                "conversationId '$conversationId' was passed but no checkpointer is configured, so history would " +
                    "silently be lost. Set checkpointer = InMemoryCheckpointer() in createAgent { }, or pass " +
                    "conversationId = null for a stateless run.",
            )
        }
        val durable = DurableRunState(store, runId, currentCoroutineContext())
        durable.version = durable.store.saveRun(
            runId, RunStatus.Running, TurnCheckpoint.encode(TurnCheckpoint.Started(message, conversationId), owner),
            RunSnapshot.NO_VERSION,
        )
        return TurnSession(durable, null, owner)
    }

    /**
     * Loads paused run [runId] of [owner], checks this agent can resume it, records [decisions], and returns its
     * session; nothing is recorded when a check fails. A run the store does not have and one of another owner get the
     * same `RunNotFound` conflict, before anything else is read from it.
     */
    suspend fun resumeTurn(
        runId: String,
        context: C,
        owner: TurnOwner?,
        decisions: List<ApprovalDecision>,
        call: String,
    ): TurnSession {
        val (store, stored) = turnApprovals.ownedRun(runId, owner, call)
        val durable = DurableRunState(store, runId, currentCoroutineContext())
        durable.version = stored.run.version
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state)
        requireSameTools(toolsByName, runId, checkpoint)
        requireSameHistory(checkpointer, runId, checkpoint)
        requireSettledBindings(toolsByName, runId, checkpoint, context, stored)
        val rejections = turnApprovals.decide(store, runId, decisions)
        return TurnSession(durable, checkpoint, owner, rejections)
    }
}

/** The message and conversation the turn of [this] session was started with. */
internal fun TurnSession.restoredInput(): Pair<String, String?> = when (val checkpoint = restored) {
    is TurnCheckpoint.Started -> checkpoint.message to checkpoint.conversationId
    is TurnCheckpoint.Tools -> "" to checkpoint.conversationId
    null -> throw IllegalStateException("A resumed turn has the checkpoint it was resumed from.")
}
