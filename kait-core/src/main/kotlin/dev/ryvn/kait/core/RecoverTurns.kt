@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.resume
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant

/**
 * Experimental: the owner the turn of this run was started for, which `resume` takes; null for a turn started without one
 * and for a run that is no turn. It is who the run belongs to and says nothing about who asks: a request's own owner still
 * comes from its session.
 */
@ExperimentalKaitApi
public fun StoredRun.turnOwner(): TurnOwner? = TurnCheckpoint.ownerOf(run.state)

/**
 * Experimental: what [recoverTurns] found of one turn that is neither finished nor just waiting for an approval: it was
 * [Resumed], it is [StillRunning], it [NeedsAPerson], or it was [Refused]. Only [recoverTurns] creates them.
 */
@ExperimentalKaitApi
public sealed interface RecoveredTurn {
    /** Id of the turn's run. */
    public val runId: String

    /** The turn's worker was gone; this call resumed the turn, and [turn] is what it came to. */
    public class Resumed internal constructor(
        /** What the turn came to: completed, waiting for a person, or stopped because someone asked it to. */
        public val turn: Turn,
    ) : RecoveredTurn {
        override val runId: String get() = turn.runId

        override fun equals(other: Any?): Boolean = other is Resumed && turn == other.turn

        override fun hashCode(): Int = turn.hashCode()

        override fun toString(): String = "RecoveredTurn.Resumed(turn=$turn)"
    }

    /**
     * A worker holds the turn, or a write that a stopped worker sent may still take effect. Nothing was done. Look again
     * after [until].
     */
    public class StillRunning internal constructor(
        override val runId: String,
        /** Instant on the store's time at which the lease ends unless its worker renews it; null when the store does not say. */
        public val until: Instant?,
    ) : RecoveredTurn {
        override fun equals(other: Any?): Boolean = other is StillRunning && runId == other.runId && until == other.until

        override fun hashCode(): Int = listOf(runId, until).hashCode()

        override fun toString(): String = "RecoveredTurn.StillRunning(runId=$runId, until=$until)"
    }

    /**
     * The turn stopped while a write ran, so nobody recorded whether that write took effect. It is not sent again and not
     * settled here: for each of [openWrites] ask the other system by its idempotency key, then record the answer with
     * `reconcileCompleted` or `reconcileFailed`. The next [recoverTurns] goes on with the turn, or leaves it to wait for the
     * approval it asked for: a turn goes on after a write whose end it could not record, and may then ask for one.
     */
    public class NeedsAPerson internal constructor(
        override val runId: String,
        /** The writes without a recorded end. [RunToolCall.runId] is a child agent's run when the write is its. */
        public val openWrites: List<RunToolCall>,
    ) : RecoveredTurn {
        override fun equals(other: Any?): Boolean =
            other is NeedsAPerson && runId == other.runId && openWrites == other.openWrites

        override fun hashCode(): Int = listOf(runId, openWrites).hashCode()

        override fun toString(): String = "RecoveredTurn.NeedsAPerson(runId=$runId, openWrites=$openWrites)"
    }

    /**
     * The turn was not taken up, or its resume failed, with [error]; the turn is as `resume` leaves it. The other turns
     * went on.
     */
    public class Refused internal constructor(
        override val runId: String,
        /**
         * Why: KAIT-E221 for a turn that ran under another configuration than this agent's or was started without a run
         * lease, and otherwise what `resume` or the caller's `context` threw.
         */
        public val error: Exception,
    ) : RecoveredTurn {
        override fun equals(other: Any?): Boolean = other is Refused && runId == other.runId && error == other.error

        override fun hashCode(): Int = listOf(runId, error).hashCode()

        override fun toString(): String = "RecoveredTurn.Refused(runId=$runId, error=$error)"
    }
}

/**
 * Experimental: resumes the turns of this agent whose worker is gone, one after another, and returns what it found. A
 * worker that runs a turn holds the lease of its run and renews it, so a turn is free when its worker gave the lease up
 * or stopped renewing it 30 seconds ago ([RunLeases]). Call it when the application starts and then from its scheduler, in one
 * instance or in all: the lease lets one of them resume a turn, and the others get [RecoveredTurn.StillRunning].
 *
 * [context] gives the context of the turn's owner, null for a turn started without one, as the call that started the
 * turn got it. When it throws, that turn is [RecoveredTurn.Refused].
 *
 * It reads the store's runs that are not finished and leaves out turns that only wait for an approval, a child agent's (its
 * root turn is resumed), the turn of a run scope's step (open the scope again) and runs that are no turn. A turn goes on as with
 * `resume`: recorded steps are read back, and a write without a recorded end is neither sent again nor settled
 * ([RecoveredTurn.NeedsAPerson]).
 *
 * A turn that ran under another configuration is [RecoveredTurn.Refused] with KAIT-E221: it may be another agent's on the
 * same store. The configuration is what `manifest()` returns, so it changes with the model, the tools, the limits and the version of
 * Kait; it does not hold the instructions, so two agents that differ in nothing else are one here and need a store each.
 * Pass [evenWithChangedAgent] when every turn of the store is this agent's, so that turns stopped by a release that changed
 * it go on; tools that no longer fit are refused even then.
 *
 * A turn started without a lease, by Kait 0.3 or earlier, is [RecoveredTurn.Refused] too: nothing tells whether it still
 * runs. `resume` continues it once the process that ran it is gone.
 *
 * At most [limit] turns are taken up in one call, those whose resume fails included; the turns found on the way are
 * returned as well. Throws KaitConfigurationException for an agent without an execution store or whose store has no run
 * leases (KAIT-E220), and for an agent of another runtime (KAIT-E219).
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.recoverTurns(
    limit: Int = 100,
    evenWithChangedAgent: Boolean = false,
    context: suspend (owner: TurnOwner?) -> C,
): List<RecoveredTurn> {
    require(limit > 0) { "limit must be positive; got $limit." }
    val agent = builtInAgent(this) ?: throw KaitConfigurationException(
        "KAIT-E219",
        "recoverTurns needs an agent that createAgent { } of kait-core built, and this one is of another class, so no turn " +
            "was resumed. Call it on the agent that your class wraps.",
    )
    val store = agent.executionStore ?: throw noTurnStore("recoverTurns")
    if (store !is RunLeases) throw noLeases(store)
    val sweep = RecoverySweep(agent, store, evenWithChangedAgent, context)
    var after: String? = null
    while (true) {
        val page = store.listResumableRuns(RECOVERY_PAGE, after)
        for (run in page) {
            sweep.visit(run)
            if (sweep.taken == limit) return sweep.found
        }
        after = page.lastOrNull()?.runId ?: return sweep.found
    }
}

/** One call of [recoverTurns]: what it [found], and how many turns it has [taken] up. */
private class RecoverySweep<C>(
    private val agent: LoopAgent<C>,
    private val store: RunLeases,
    private val evenWithChangedAgent: Boolean,
    private val context: suspend (TurnOwner?) -> C,
) {
    val found: MutableList<RecoveredTurn> = ArrayList()

    var taken: Int = 0
        private set

    suspend fun visit(run: RunSnapshot) {
        if (!isRootTurn(run)) return
        found += (if (run.status == RunStatus.Running) recovered(run) else waitingOverOpenWrites(run.runId)) ?: return
    }

    /**
     * What there is to say of waiting turn [runId]: the person it waits for decides one call and hears nothing of an earlier
     * write, of the turn or of a child agent below it, whose end nobody recorded. Null when every write has its end.
     */
    private suspend fun waitingOverOpenWrites(runId: String): RecoveredTurn? {
        val open = ArrayList<RunToolCall>()
        val leases = ArrayList<Instant>()
        var next: String? = runId
        while (next != null) {
            val stored = store.loadRun(next) ?: break
            if (stored.run.status != RunStatus.Waiting) break
            open += openWritesOf(stored)
            leases += stored.outcomeUnknown.mapNotNull(::leaseEnd)
            next = TurnCheckpoint.childOf(stored.run.state)
        }
        if (open.isEmpty()) return null
        val until = leases.maxOrNull()
        return if (until != null && store.now() < until) RecoveredTurn.StillRunning(runId, until) else RecoveredTurn.NeedsAPerson(runId, open)
    }

    /** What became of the turn of [run]; null when it ended, or came to wait for a person, since it was listed. */
    private suspend fun recovered(run: RunSnapshot): RecoveredTurn? {
        val runId = run.runId
        // Only a turn created under a lease has one, so only its lease says whether it runs.
        if (!TurnCheckpoint.isLeased(run.state)) return RecoveredTurn.Refused(runId, startedWithoutLease(runId))
        return try {
            store.withRunLease(runId) { resumed(runId) }
        } catch (e: CancellationException) {
            if (!cancelledInside(e)) throw e
            RecoveredTurn.Refused(runId, e)
        } catch (e: ExecutionConflictException) {
            refusal(runId, e)
        } catch (e: Exception) {
            RecoveredTurn.Refused(runId, e)
        }
    }

    /** Resumes turn [runId], whose lease is held: read again, because another worker may have gone on with it since it was listed. */
    private suspend fun resumed(runId: String): RecoveredTurn? {
        val stored = store.loadRun(runId) ?: return null
        if (stored.run.status != RunStatus.Running) return null
        if (!evenWithChangedAgent && TurnCheckpoint.configOf(stored.run.state) != agent.configurationHash) throw otherConfiguration(runId)
        val owner = stored.turnOwner()
        val callContext = context(owner)
        val turn = try {
            agent.resume(runId, callContext, owner)
        } catch (e: ExecutionConflictException) {
            throw e
        } catch (e: Throwable) {
            taken++
            throw e
        }
        taken++
        return RecoveredTurn.Resumed(turn)
    }

    private suspend fun refusal(runId: String, conflict: ExecutionConflictException): RecoveredTurn? = when (conflict.reason) {
        ExecutionConflictReason.StepRunning -> RecoveredTurn.StillRunning(runId, conflict.leaseUntil)
        ExecutionConflictReason.StepOutcomeUnknown -> {
            val open = store.loadRun(conflict.runId)?.let(::openWritesOf).orEmpty()
            if (open.isEmpty()) RecoveredTurn.Refused(runId, conflict) else RecoveredTurn.NeedsAPerson(runId, open)
        }
        ExecutionConflictReason.RunFinished, ExecutionConflictReason.RunNotFound ->
            if (conflict.runId == runId) null else RecoveredTurn.Refused(runId, conflict)
        else -> RecoveredTurn.Refused(runId, conflict)
    }
}

@OptIn(ExperimentalKaitApi::class)
private fun openWritesOf(run: StoredRun): List<RunToolCall> = run.toolWrites().filter { it.outcome == ToolCallOutcome.Unknown }

/** True for a turn that `resume` may be called for. */
private fun isRootTurn(run: RunSnapshot): Boolean {
    val state = run.state as? JsonObject ?: return false
    return TurnCheckpoint.isTurn(state) && TurnCheckpoint.scopeStepOf(state) == null &&
        (!isChildRunId(run.runId) || TurnCheckpoint.isLegacy(state))
}

private fun noLeases(store: ExecutionStore) = KaitConfigurationException(
    "KAIT-E220",
    "recoverTurns needs an execution store with run leases, which tell a turn that stopped from one that still runs, and " +
        "${store::class.simpleName ?: "this store"} has none, so no turn was resumed. Use JdbcExecutionStore, or implement RunLeases " +
        "in your store; one that wraps another store forwards them to it.",
)

private fun startedWithoutLease(runId: String) = KaitConfigurationException(
    "KAIT-E221",
    "Turn '$runId' was started without a run lease, as Kait 0.3 and earlier start one, so nothing tells whether it still runs, and " +
        "it was not resumed. Once the process that ran it is gone, continue it with resume('$runId', ...).",
)

private fun otherConfiguration(runId: String) = KaitConfigurationException(
    "KAIT-E221",
    "Turn '$runId' ran under another configuration than this agent's, so it may be another agent's turn, and it was not resumed. " +
        "Call recoverTurns on the agent that started it. If this agent started it before a release changed the agent or Kait, pass " +
        "evenWithChangedAgent = true, or continue it with resume('$runId', ...).",
)

/** How many runs [recoverTurns] reads at a time. */
private const val RECOVERY_PAGE = 100
