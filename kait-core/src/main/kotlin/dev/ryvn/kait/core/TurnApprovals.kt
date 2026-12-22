@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * The approvals of paused turns kept in [executionStore]: who may see a run, the decisions recorded on it and the
 * approvals it still waits for. [inputError] checks an approver's changed arguments and [pendingApproval] describes an
 * approval a turn waits for.
 */
internal class TurnApprovals(
    private val executionStore: ExecutionStore?,
    private val toolsByName: Map<String, Tool>,
    private val inputError: (Tool, JsonObject) -> String?,
    private val pendingApproval: (String, String, String, JsonObject, ApprovalBinding, Instant) -> PendingApproval,
) {
    /**
     * The unfinished run [runId] of [owner] in the execution store: a run the store does not have and one of another
     * owner get the same `RunNotFound` conflict, before anything else is read from it, and a finished run `RunFinished`.
     */
    suspend fun ownedRun(runId: String, owner: TurnOwner?, call: String): Pair<ExecutionStore, StoredRun> {
        require(runId.isNotBlank()) { "$call needs the run id that start returned in Turn.AwaitingApproval.runId." }
        val store = executionStore ?: throw noTurnStore(call)
        val stored = store.loadRun(runId)
        if (stored == null || TurnCheckpoint.ownerOf(stored.run.state) != owner || childOnly(runId, stored)) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        if (stored.run.status == RunStatus.Finished) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version)
        }
        return store to stored
    }

    suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> {
        val (store, stored) = ownedRun(runId, owner, "pendingApprovals")
        return stillPending(runId, store, stored)
    }

    suspend fun decide(runId: String, owner: TurnOwner?, decisions: Array<out ApprovalDecision>): List<PendingApproval> {
        val (store, _) = ownedRun(runId, owner, "decide")
        return stillPending(runId, store, recordDecisions(store, runId, decisions.toList()))
    }

    suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> {
        val (store, stored) = visibleRun(runId, listOf(approvalId), approver, "pendingApprovalsFor")
        return stillPending(runId, store, stored).filter { accepted(stored, it.approvalId, approver) }
    }

    suspend fun approvalByReference(reference: String): ApprovalRecord? {
        val store = executionStore ?: throw noTurnStore("approvalByReference")
        return store.approvalByReference(reference)
    }

    suspend fun decideAsApprover(runId: String, decisions: Array<out ApprovalDecision>): List<PendingApproval> {
        require(decisions.isNotEmpty()) { "decideAsApprover needs at least one decision." }
        val approver = decisions.first().decidedBy
        require(decisions.all { it.decidedBy == approver }) {
            "decideAsApprover records the decisions of one decider; pass the decisions of each decider in its own call."
        }
        val (store, _) = visibleRun(runId, decisions.map { it.approvalId }, approver, "decideAsApprover")
        val after = recordDecisions(store, runId, decisions.toList())
        return stillPending(runId, store, after).filter { accepted(after, it.approvalId, approver) }
    }

    /**
     * The turn [runId] as an approver who is not its owner may see it: only when each of [approvalIds] is an approval of
     * the run that its tool's approver rule accepts [approver] for. A missing run, a missing approval and a refusal are
     * the same `RunNotFound`, before anything else is read, so a caller the rule refuses learns nothing; a finished run
     * is `RunFinished` after that check.
     */
    private suspend fun visibleRun(
        runId: String,
        approvalIds: List<String>,
        approver: String,
        call: String,
    ): Pair<ExecutionStore, StoredRun> {
        require(runId.isNotBlank()) { "$call needs the run id of the turn the approval belongs to." }
        require(approver.isNotBlank()) { "$call needs the principal of the person deciding, such as their user id." }
        val store = executionStore ?: throw noTurnStore(call)
        val stored = store.loadRun(runId)
        if (stored == null || TurnCheckpoint.ownerOf(stored.run.state) == null || childOnly(runId, stored) ||
            approvalIds.isEmpty() || !approvalIds.all { accepted(stored, it, approver) }
        ) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        if (stored.run.status == RunStatus.Finished) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version)
        }
        return store to stored
    }

    /** True when [approvalId] is an approval of [stored] whose tool's approver rule accepts [approver]. */
    private suspend fun accepted(stored: StoredRun, approvalId: String, approver: String): Boolean {
        val approval = stored.approvals.firstOrNull { it.approvalId == approvalId } ?: return false
        val rule = toolsByName[approval.binding.toolName]?.approval ?: return false
        return rule.accepts(approval, approver)
    }

    /**
     * Records [decisions] for run [runId] with [decide]'s checks, then records each rejection's denial at once, and
     * returns the run as stored after.
     */
    private suspend fun recordDecisions(store: ExecutionStore, runId: String, decisions: List<ApprovalDecision>): StoredRun {
        decide(store, runId, decisions)
        // A rejection's message lives only in the memory of the call that got it, so its result is recorded now, as
        // the resumed turn would record it: a later resume, in any process, reads it back and runs nothing for it.
        for (decision in decisions) {
            if (decision.approved) continue
            val approval = store.loadApproval(runId, decision.approvalId) ?: continue
            if (approval.state != ApprovalState.Denied || approval.decidedBy != decision.decidedBy) continue
            val current = store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            if (current.stepRecord(approval.binding.step) != null) continue
            store.failStep(
                runId, approval.binding.step,
                rejectedPayload(denialText(approval.approvalId, decision.message)), current.run.version,
            )
        }
        return store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
    }

    /**
     * The approvals the paused step of [stored] still waits for, in call order: for each call with a binding settled at
     * the pause and no result, its latest approval when it is pending, of that binding and not expired at the store's
     * time.
     */
    private suspend fun stillPending(runId: String, store: ExecutionStore, stored: StoredRun): List<PendingApproval> {
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state) as? TurnCheckpoint.Tools ?: return emptyList()
        val now = store.now()
        return checkpoint.bindings.toSortedMap().mapNotNull { (index, binding) ->
            if (index in checkpoint.results) return@mapNotNull null
            val call = checkpoint.calls.getOrNull(index) ?: return@mapNotNull null
            val approval = stored.approvals.lastOrNull { it.binding.step == binding.step } ?: return@mapNotNull null
            if (approval.state != ApprovalState.Pending || approval.binding != binding || !now.isBefore(approval.expiresAt)) {
                return@mapNotNull null
            }
            pendingApproval(approval.approvalId, call.id, call.name, call.arguments, approval.binding, approval.expiresAt)
                .withReference(store.approvalReference(runId, approval.approvalId))
        }
    }

    /**
     * Records [decisions] for run [runId] after checking them all: an approval the run does not have, a tool this agent
     * does not declare with requireApproval, a decider the tool's rule refuses, an expired approval or one decided
     * otherwise before refuses them all, and nothing is recorded. The same decision recorded before counts as applied.
     * A store refusal while recording them, when another decider or the clock got there first, leaves the ones before it
     * recorded and throws. Decisions never change the run's state or version. Returns the rejection messages, by approval.
     */
    suspend fun decide(
        store: ExecutionStore,
        runId: String,
        decisions: List<ApprovalDecision>,
    ): Map<String, TurnCheckpoint.Rejection> {
        fun same(recorded: ApprovalRecord?, decision: ApprovalDecision, edit: JsonObject?): Boolean =
            recorded != null && recorded.decidedBy == decision.decidedBy && recorded.editedArguments == edit &&
                recorded.state == if (decision.approved) ApprovalState.Approved else ApprovalState.Denied
        val checked = decisions.map { decision ->
            val approval = store.loadApproval(runId, decision.approvalId) ?: throw KaitConfigurationException(
                "KAIT-E139",
                "Run '$runId' has no approval '${decision.approvalId}', so none of the decisions passed was recorded and " +
                    "nothing ran. Decide the approvals listed in Turn.AwaitingApproval.approvals of this run.",
            )
            val declared = toolsByName[approval.binding.toolName]?.approval ?: throw changedSetup(
                runId,
                "approval '${decision.approvalId}' is for tool '${approval.binding.toolName}', which this agent does " +
                    "not declare with requireApproval",
            )
            val edit = decision.arguments?.takeIf { canonicalArgumentsHash(it) != approval.binding.argumentsHash }
            if (edit != null) requireEditable(runId, approval, declared, edit)
            val refused = when {
                same(approval, decision, edit) -> null
                approval.state == ApprovalState.Expired -> ExecutionConflictReason.ApprovalExpired
                approval.state != ApprovalState.Pending -> ExecutionConflictReason.ApprovalDecided
                !declared.accepts(approval, decision.decidedBy) -> ExecutionConflictReason.ApproverRefused
                else -> null
            }
            if (refused != null) throw ExecutionConflictException(runId, refused, approvalId = decision.approvalId)
            Triple(decision, declared, edit)
        }
        for ((decision, declared, edit) in checked) {
            try {
                if (edit == null) {
                    store.decideApproval(runId, decision.approvalId, decision.approved, decision.decidedBy) { pending, by ->
                        declared.accepts(pending, by)
                    }
                } else {
                    val pending = store.loadApproval(runId, decision.approvalId)
                    if (pending?.state == ApprovalState.Pending && !declared.accepts(pending, decision.decidedBy)) {
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApproverRefused, approvalId = decision.approvalId)
                    }
                    store.approveWithArguments(runId, decision.approvalId, edit, decision.decidedBy)
                }
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.ApprovalDecided ||
                    !same(store.loadApproval(runId, decision.approvalId), decision, edit)
                ) {
                    throw e
                }
            }
        }
        return decisions.mapNotNull { decision ->
            decision.message?.let { decision.approvalId to TurnCheckpoint.Rejection(decision.decidedBy, it) }
        }.toMap()
    }

    /**
     * KAIT-E140 unless [approval]'s tool is declared editable and [arguments] decode as its input, checked before any
     * decision is recorded.
     */
    private fun requireEditable(runId: String, approval: ApprovalRecord, declared: ToolApproval<*, *>, arguments: JsonObject) {
        val name = approval.binding.toolName
        if (!declared.editable) {
            throw KaitConfigurationException(
                "KAIT-E140",
                "Approval '${approval.approvalId}' of run '$runId' is for tool '$name', which is not declared editable, " +
                    "so it cannot be approved with other arguments; none of the decisions passed was recorded and " +
                    "nothing ran. Approve the call as requested, reject it with a message saying what to change, or " +
                    "declare the tool with requireApproval(..., editable = true).",
            )
        }
        val error = inputError(toolsByName.getValue(name), arguments) ?: return
        throw KaitConfigurationException(
            "KAIT-E140",
            "The arguments given with approval '${approval.approvalId}' of run '$runId' are not an input of tool " +
                "'$name' ($error), so none of the decisions passed was recorded and nothing ran. Pass arguments " +
                "that match the tool's schema.",
        )
    }
}

/**
 * True when run [runId] is reachable only through its root run: a child run's id, unless it names a format 2 turn,
 * which an earlier version may have started under such an id.
 */
internal fun childOnly(runId: String, stored: StoredRun): Boolean = isChildRunId(runId) && !TurnCheckpoint.isLegacy(stored.run.state)

internal fun noTurnStore(call: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E220",
    "$call needs an execution store to keep a turn that pauses for a person, but this agent has none, so nothing " +
        "ran. Set executionStore = InMemoryExecutionStore() in createAgent { } for one process, or a " +
        "JdbcExecutionStore to resume in another.",
)
