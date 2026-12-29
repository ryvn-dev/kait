@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.TurnOwner
import kotlinx.coroutines.currentCoroutineContext

/**
 * The turns kept in [executionStore], runs that can pause for a person: [checkStart] and [openTurn] create one, and
 * [resumeTurn] loads a paused one through [turnApprovals], checks that it resumes only as it paused and records the
 * decisions passed. Each new turn runs under the run's lease when the store keeps leases. Each turn names the agent's
 * [configuration] by the hash of its manifest.
 */
internal class TurnCalls<C>(
    private val executionStore: ExecutionStore?,
    private val checkpointer: Checkpointer?,
    private val toolsByName: Map<String, Tool>,
    private val turnApprovals: TurnApprovals,
    private val children: Map<String, LoopAgent<C>> = emptyMap(),
    /** KAIT-E149 when the caller runs inside a run that holds this conversation. */
    private val requireNotHeld: suspend (conversationId: String?) -> Unit,
    private val configuration: () -> AgentConfiguration,
) {
    private val delegates: Boolean get() = children.isNotEmpty()

    /**
     * KAIT-E221 unless the delegation [checkpoint] of run [runId] stopped in is the one this agent makes now: its child
     * agent exists with the tools the link is bound to, and so does each child run below it that is still open, checked
     * before anything is recorded or run.
     */
    suspend fun requireSameChildren(store: ExecutionStore, runId: String, checkpoint: TurnCheckpoint, owner: TurnOwner?, context: C) {
        val paused = checkpoint as? TurnCheckpoint.Tools ?: return
        val link = paused.link?.takeIf { it.index !in paused.results } ?: return
        val child = children[link.name]
            ?: throw changedSetup(runId, "its call ${link.index} is to child agent '${link.name}', which this agent does not have")
        val message = childMessage(paused.calls[link.index].arguments)
            ?: throw changedSetup(runId, "its call ${link.index} to child agent '${link.name}' has no message")
        if (childBinding(link.name, message, child.declaredTools, owner) != link.binding) {
            throw changedSetup(runId, "child agent '${link.name}' has other tools, or acts for another owner, than when its run was linked")
        }
        if (!link.created) return
        val stored = store.loadRun(link.childId)?.takeIf { it.run.status != RunStatus.Finished } ?: return
        child.requireResumable(store, link.childId, stored, owner, context)
    }

    /** KAIT-E221 unless this agent can continue child run [childId] as [stored] holds it, and every run below it. */
    suspend fun requireResumable(store: ExecutionStore, childId: String, stored: StoredRun, owner: TurnOwner?, context: C) {
        val checkpoint = TurnCheckpoint.decode(childId, stored.run.state)
        requireSameTools(toolsByName, childId, checkpoint, stored)
        requireSettledBindings(toolsByName, childId, checkpoint, context, stored)
        requireSameChildren(store, childId, checkpoint, owner, context)
    }

    /** Checks that a new turn [runId] may start, before anything is written or leased, and returns its store. */
    suspend fun checkStart(conversationId: String?, runId: String, owner: TurnOwner?, call: String): ExecutionStore {
        require(runId.isNotBlank()) {
            "$call needs a non-blank runId: pass a stable id for the turn, such as one derived from the request, to resume it by."
        }
        val store = executionStore ?: throw noTurnStore(call)
        // Only the runtime starts a child run, from its parent's call: a public call never names one.
        if (isChildRunId(runId)) throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        if (owner == null && (delegates || toolsByName.values.any { it.approval != null })) {
            val why = if (delegates) "hands work to a child agent, whose run is kept for the same owner" else "has a tool declared with requireApproval"
            throw KaitConfigurationException(
                "KAIT-E222",
                "$call needs the turn's owner, because this agent $why, so nothing ran. Pass owner = " +
                    "TurnOwner(principal, tenant) built from the authenticated session (never from a request body); " +
                    "resume then continues the turn only for the same owner.",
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
        requireNotHeld(conversationId)
        return store
    }

    /**
     * Creates turn [runId] in [store], started with [input], as [lineage] places it; under the run's lease when it is
     * leased, so the run is leased for good. The run's record then names the configuration it starts under; a start that
     * stops before that leaves a turn that ran nothing and can be resumed.
     */
    suspend fun openTurn(
        store: ExecutionStore,
        input: RunInput,
        conversationId: String?,
        runId: String,
        owner: TurnOwner?,
        lineage: TurnLineage,
    ): TurnSession {
        val durable = DurableRunState(store, runId, currentCoroutineContext(), configuration)
        durable.version = durable.store.saveRun(
            runId, RunStatus.Running,
            TurnCheckpoint.encode(TurnCheckpoint.Started(input.text, conversationId), owner, configuration().hash, lineage, files = input.files),
            RunSnapshot.NO_VERSION,
        )
        durable.recorder?.useConfiguration()
        return TurnSession(durable, null, owner, configuration().hash, lineage = lineage, files = input.files)
    }

    /** True when a new turn runs under its run's lease: its store keeps leases. */
    fun leasesNewTurns(): Boolean = executionStore is RunLeases

    /** A run its owner may resume, [stored] as it was read; [leased] says that its resume runs under its lease. */
    class OwnedTurn(val store: ExecutionStore, val stored: StoredRun, val leased: Boolean)

    /**
     * Loads run [runId] for [owner] to resume. A run the store does not have and one of another owner get the same
     * `RunNotFound` conflict, before anything else is read from it. The turn of a run scope's step goes on in that step
     * alone (KAIT-E255), which records its answer.
     */
    suspend fun ownedTurn(runId: String, owner: TurnOwner?, call: String): OwnedTurn {
        val (store, stored) = turnApprovals.ownedRun(runId, owner, call)
        TurnCheckpoint.scopeStepOf(stored.run.state)?.let { throw resumedAlone(runId, TurnCheckpoint.parentOf(stored.run.state), it, call) }
        return OwnedTurn(store, stored, store is RunLeases && TurnCheckpoint.isLeased(stored.run.state))
    }

    /**
     * Checks this agent can resume [turn], run [runId] of [owner], records [decisions], and returns its session;
     * nothing is recorded when a check fails. A leased turn is read again, now that its lease is held.
     */
    suspend fun resumeTurn(
        turn: OwnedTurn,
        runId: String,
        context: C,
        owner: TurnOwner?,
        decisions: List<ApprovalDecision>,
        call: String,
    ): TurnSession {
        val store = turn.store
        val stored = if (turn.leased) turnApprovals.ownedRun(runId, owner, call).second else turn.stored
        val durable = DurableRunState(store, runId, currentCoroutineContext(), configuration)
        durable.version = stored.run.version
        val decoded = TurnCheckpoint.decodeTurn(runId, stored.run.state)
        val checkpoint = requireFinishable(checkpointer, runId, decoded.checkpoint)
        requireEarlierStepsEnded(store, checkpoint, stored)
        requireSameTools(toolsByName, runId, checkpoint, stored)
        val current = requireSameHistory(checkpointer, runId, checkpoint)
        requireSettledBindings(toolsByName, runId, checkpoint, context, stored)
        requireSameChildren(store, runId, checkpoint, owner, context)
        requireNotHeld(checkpoint.conversationId())
        val rejections = turnApprovals.decide(store, runId, decisions)
        return TurnSession(
            durable, current.withRecordedEnds(stored), owner, configuration().hash, rejections, decoded.lineage,
            TurnSession.StoredAs(stored.run.status, decoded.format), decoded.files,
        )
    }

    /**
     * Loads child run [childId] of parent [parentId], as [stored] holds it, to continue under its lease in [store]:
     * KAIT-E221 when it was linked to another call than [expected] or paused under another setup of this agent.
     */
    suspend fun reopenChild(
        store: ExecutionStore,
        parentId: String,
        childId: String,
        stored: StoredRun,
        expected: ChildLink,
        owner: TurnOwner?,
        context: C,
    ): TurnSession {
        val decoded = TurnCheckpoint.decodeTurn(childId, stored.run.state)
        if (!expected.sameAs(decoded.lineage.child)) {
            throw changedSetup(parentId, "child run of agent '${expected.name}' was linked to another call or agent setup")
        }
        requireEarlierStepsEnded(store, decoded.checkpoint, stored)
        requireSameTools(toolsByName, childId, decoded.checkpoint, stored)
        requireSettledBindings(toolsByName, childId, decoded.checkpoint, context, stored)
        val durable = DurableRunState(store, childId, currentCoroutineContext(), configuration)
        durable.version = stored.run.version
        return TurnSession(
            durable, decoded.checkpoint.withRecordedEnds(stored), owner, configuration().hash, lineage = decoded.lineage,
            restoredAs = TurnSession.StoredAs(stored.run.status, decoded.format), files = decoded.files,
        )
    }
}

/** What the turn of [this] session was started with, and its conversation. */
internal fun TurnSession.restoredInput(): Pair<RunInput, String?> {
    val checkpoint = restored ?: throw IllegalStateException("A resumed turn has the checkpoint it was resumed from.")
    return RunInput((checkpoint as? TurnCheckpoint.Started)?.message ?: "", files) to checkpoint.conversationId()
}

private fun TurnCheckpoint.conversationId(): String? = when (this) {
    is TurnCheckpoint.Started -> conversationId
    is TurnCheckpoint.Progressed -> progress.conversationId
}
