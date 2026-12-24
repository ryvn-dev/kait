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
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * The approvals of paused turns kept in [executionStore]: who may see a run, the decisions recorded on it and the
 * approvals it still waits for. [inputError] checks an approver's changed arguments, [pendingApproval] describes an
 * approval a turn waits for, and [reasonOf] is a tool's `because`, if it has one.
 */
internal class TurnApprovals(
    private val executionStore: ExecutionStore?,
    private val toolsByName: Map<String, Tool>,
    private val inputError: (Tool, JsonObject) -> String?,
    private val pendingApproval: (String, String, String, JsonObject, ApprovalBinding, Instant) -> PendingApproval,
    private val reasonOf: (Tool) -> ((JsonObject, List<JsonObject>) -> String)?,
    private val childApprovals: (String) -> TurnApprovals? = { null },
) {
    /**
     * The unfinished run [runId] of [owner] in the execution store: a run the store does not have and one of another
     * owner get the same `RunNotFound` conflict, before anything else is read from it, and a finished run `RunFinished`.
     */
    suspend fun ownedRun(runId: String, owner: TurnOwner?, call: String): Pair<ExecutionStore, StoredRun> {
        val (store, stored) = ownedOrFinished(runId, owner, call)
        if (stored.run.status == RunStatus.Finished) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version)
        }
        return store to stored
    }

    /** [ownedRun], and a finished run of [owner] too. */
    private suspend fun ownedOrFinished(runId: String, owner: TurnOwner?, call: String): Pair<ExecutionStore, StoredRun> {
        require(runId.isNotBlank()) { "$call needs the run id that start returned in Turn.AwaitingApproval.runId." }
        val store = executionStore ?: throw noTurnStore(call)
        val stored = store.loadRun(runId)
        if (stored == null || TurnCheckpoint.ownerOf(stored.run.state) != owner || childOnly(runId, stored)) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        return store to stored
    }

    suspend fun requestStop(runId: String, owner: TurnOwner?, by: String, reason: String?, resumable: Boolean): StopRequest =
        ownedOrFinished(runId, owner, "requestStop").first.stopRun(runId, by, reason, resumable).request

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
        return store.approvalByReference(reference)?.let { inRoot(store, it) }
    }

    /**
     * [approval] as its root run shows it: itself, or, for a child run's, under the root's run id and the alias the
     * root shows, the only names a caller can decide it by. Null once the root went on past the child. The turn of a run
     * scope's step is a root here.
     */
    private suspend fun inRoot(store: ExecutionStore, approval: ApprovalRecord): ApprovalRecord? {
        val childId = approval.binding.runId
        if (!isChildRunId(childId)) return approval
        val child = store.loadRun(childId) ?: return null
        if (!childOnly(childId, child)) return approval
        if (child.run.status == RunStatus.Finished) return null
        val parentId = TurnCheckpoint.decodeTurn(childId, child.run.state).lineage.child?.parentId ?: return null
        val link = store.loadRun(parentId)?.let(::linkOf)?.takeIf { it.childId == childId } ?: return null
        val alias = link.aliases.entries.firstOrNull { it.value == approval.approvalId }?.key ?: return null
        return inRoot(store, approval.withApprovalId(alias).withBinding(approval.binding.withRunId(parentId)))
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

    /**
     * True when [approvalId] is an approval of [stored] whose tool's approver rule accepts [approver], or the alias of
     * one of its child run's approvals that the child agent's rule accepts [approver] for.
     */
    private suspend fun accepted(stored: StoredRun, approvalId: String, approver: String): Boolean {
        val approval = stored.approvals.firstOrNull { it.approvalId == approvalId }
        if (approval != null) {
            val rule = toolsByName[approval.binding.toolName]?.approval ?: return false
            return rule.accepts(approval, approver)
        }
        val link = linkOf(stored) ?: return false
        val childApprovalId = link.aliases[approvalId] ?: return false
        val child = childApprovals(link.name) ?: return false
        val childStored = executionStore?.loadRun(link.childId) ?: return false
        return child.accepted(childStored, childApprovalId, approver)
    }

    /** The link of [stored]'s paused child call, when it waits on one; null otherwise. */
    private fun linkOf(stored: StoredRun): ParentLink? {
        val state = stored.run.state as? JsonObject ?: return null
        if (stored.run.status == RunStatus.Finished || !TurnCheckpoint.isTurn(state)) return null
        val checkpoint = TurnCheckpoint.decode(stored.run.runId, state) as? TurnCheckpoint.Tools ?: return null
        return checkpoint.link?.takeIf { it.created && it.index !in checkpoint.results }
    }

    /**
     * Records [decisions] for run [runId] with [decide]'s checks, then records each rejection's denial at once, and
     * returns the run as stored after.
     */
    private suspend fun recordDecisions(store: ExecutionStore, runId: String, decisions: List<ApprovalDecision>): StoredRun {
        for (record in prepare(store, runId, decisions, recordRejections = true)) record()
        return store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
    }

    /**
     * Records the denial of each rejection of [decisions] at once: a rejection's message lives only in the memory of
     * the call that got it, so its result is recorded now, as the resumed turn would record it, and a later resume, in
     * any process, reads it back and runs nothing for it. A leased run records it under its lease.
     */
    private suspend fun recordRejections(store: ExecutionStore, runId: String, decisions: List<ApprovalDecision>) {
        if (decisions.all { it.approved }) return
        underLease(store, runId) {
            for (decision in decisions) {
                if (decision.approved) continue
                val approval = store.loadApproval(runId, decision.approvalId) ?: continue
                if (approval.state != ApprovalState.Denied || approval.decidedBy != decision.decidedBy) continue
                val current = store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
                if (current.toolRecord(approval.binding.step) != null) continue
                val denial = refusedStepPayload(approval.binding.toolName, denialText(approval.approvalId, decision.message))
                recordOutcome(runId, approval.binding.step, "failed") {
                    store.failStep(runId, approval.binding.step, denial, current.run.version)
                }
            }
        }
    }

    /** Runs [block] under the lease of run [runId] when the run is leased, a root or child of a delegation; else as is. */
    private suspend fun <T> underLease(store: ExecutionStore, runId: String, block: suspend () -> T): T {
        val state = store.loadRun(runId)?.run?.state
        return if (store is RunLeases && state != null && TurnCheckpoint.isLeased(state)) store.withRunLease(runId) { block() } else block()
    }

    /**
     * The approvals the paused step of [stored] still waits for, in call order: for each call with a binding settled at
     * the pause and no result, its latest approval when it is pending, of that binding and not expired at the store's
     * time.
     */
    suspend fun stillPending(runId: String, store: ExecutionStore, stored: StoredRun): List<PendingApproval> {
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state) as? TurnCheckpoint.Tools ?: return emptyList()
        val now = store.now()
        val earlier = EarlierCalls(stored, checkpoint, now)
        return checkpoint.bindings.toSortedMap().mapNotNull { (index, binding) ->
            if (index in checkpoint.results) return@mapNotNull null
            val call = checkpoint.calls.getOrNull(index) ?: return@mapNotNull null
            val approval = stored.approvals.lastOrNull { it.binding.step == binding.step } ?: return@mapNotNull null
            if (approval.state != ApprovalState.Pending || approval.binding != binding || !now.isBefore(approval.expiresAt)) {
                return@mapNotNull null
            }
            pendingApproval(approval.approvalId, call.id, call.name, call.arguments, approval.binding, approval.expiresAt)
                .withReference(store.approvalReference(runId, approval.approvalId))
                .withBecause(approvalReason(runId, toolsByName[call.name], checkpoint, index, earlier.before(index), reasonOf))
        } + childPending(store, checkpoint)
    }

    /** The approvals the child run that [checkpoint] waits on still waits for, each under the alias its parent shows. */
    private suspend fun childPending(store: ExecutionStore, checkpoint: TurnCheckpoint.Tools): List<PendingApproval> {
        val link = checkpoint.link?.takeIf { it.created && it.index !in checkpoint.results } ?: return emptyList()
        val child = childApprovals(link.name) ?: return emptyList()
        val childStored = store.loadRun(link.childId)?.takeIf { it.run.status != RunStatus.Finished } ?: return emptyList()
        val aliasOf = link.aliases.entries.associate { (alias, approvalId) -> approvalId to alias }
        return child.stillPending(link.childId, store, childStored).mapNotNull { pending ->
            aliasOf[pending.approvalId]?.let(pending::withApprovalId)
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
        for (record in prepare(store, runId, decisions, recordRejections = false)) record()
        return decisions.mapNotNull { decision ->
            decision.message?.let { decision.approvalId to TurnCheckpoint.Rejection(decision.decidedBy, it) }
        }.toMap()
    }

    /**
     * Checks [decisions] for run [runId] as [decide] does and returns the steps that record them, in order, without
     * recording any: a decision under the alias of a paused child run's approval is checked by the child agent, for
     * the child's approval, and its rejection is recorded on the child at once. [recordRejections] adds the recording
     * of the run's own rejections.
     */
    private suspend fun prepare(
        store: ExecutionStore,
        runId: String,
        decisions: List<ApprovalDecision>,
        recordRejections: Boolean,
    ): List<suspend () -> Unit> {
        val stored = store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        val link = linkOf(stored)
        val aliased = decisions.filter { link != null && it.approvalId in link.aliases }
        val own = decisions.filter { decision -> aliased.none { it === decision } }
        val steps = ArrayList<suspend () -> Unit>()
        steps += prepareOwn(store, stored, own)
        if (recordRejections && stored.run.status != RunStatus.Finished) steps += { recordRejections(store, runId, own) }
        if (link != null && aliased.isNotEmpty()) {
            val child = childApprovals(link.name) ?: throw changedSetup(
                runId, "its paused call is to child agent '${link.name}', which this agent does not have",
            )
            for (decision in aliased) {
                val forChild = listOf(decision.forApproval(link.aliases.getValue(decision.approvalId)))
                val childSteps = onChild(store, runId, link, decision.approvalId) {
                    child.prepare(store, link.childId, forChild, recordRejections = true)
                }
                steps += childSteps.map { record -> suspend { onChild(store, runId, link, decision.approvalId) { record() } } }
            }
        }
        return steps
    }

    /**
     * Runs [block], which takes the decision run [runId] got for [alias] to the child run of [link]. A refusal there is
     * about the child run, so the caller gets what it means for run [runId], with the refusal attached: a child that
     * ended or is gone leaves run [runId] as its own state says, never finished or missing with it.
     */
    private suspend fun <T> onChild(
        store: ExecutionStore,
        runId: String,
        link: ParentLink,
        alias: String,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (e: ExecutionConflictException) {
            val reason = when (e.reason) {
                ExecutionConflictReason.RunFinished, ExecutionConflictReason.RunNotFound ->
                    throw noLongerAwaited(store, runId, link, alias, e)
                ExecutionConflictReason.ApprovalDecided, ExecutionConflictReason.ApprovalExpired,
                ExecutionConflictReason.ApproverRefused,
                -> e.reason
                // Another worker holds the child run, or took it over while a rejection's result was recorded.
                ExecutionConflictReason.StepRunning, ExecutionConflictReason.StaleVersion,
                ExecutionConflictReason.StepCompleted, ExecutionConflictReason.StepFailed,
                -> ExecutionConflictReason.StepRunning
                // A decision starts no step and requests no approval.
                ExecutionConflictReason.StepOutcomeUnknown, ExecutionConflictReason.ApprovalExists,
                ExecutionConflictReason.ApprovalBindingMismatch, ExecutionConflictReason.LimitReached,
                ExecutionConflictReason.StopRequested,
                -> throw e
            }
            throw ExecutionConflictException(runId, reason, approvalId = alias).also { it.addSuppressed(e) }
        } catch (e: KaitConfigurationException) {
            throw if (e.code == NO_SUCH_APPROVAL) noLongerAwaited(store, runId, link, alias, e) else e
        }

    /**
     * What the caller of run [runId] gets for a decision on [alias] once the work below [link] that asked for it has
     * [ended]: that run [runId] finished or is gone when its own state says so, else KAIT-E139 with its status.
     */
    private suspend fun noLongerAwaited(
        store: ExecutionStore,
        runId: String,
        link: ParentLink,
        alias: String,
        ended: KaitException,
    ): KaitException {
        val run = store.loadRun(runId)?.run
        if (run == null || run.status == RunStatus.Finished) {
            val reason = if (run == null) ExecutionConflictReason.RunNotFound else ExecutionConflictReason.RunFinished
            return ExecutionConflictException(runId, reason, actualVersion = run?.version, approvalId = alias)
                .also { it.addSuppressed(ended) }
        }
        val (why, next) = if (goneBelow(store, link, alias)) {
            "a run of the delegated work that asked for it is gone from the execution store" to
                "; when that fails with RunNotFound for the run that is gone, end the turn with finishRun"
        } else {
            "the delegated work that asked for it has ended" to ", and the turn goes on from what is recorded"
        }
        return KaitConfigurationException(
            NO_SUCH_APPROVAL,
            "Run '$runId' no longer waits for approval '$alias': $why. This decision changes nothing and nothing ran. " +
                "Run '$runId' itself is not finished, its status is ${run.status}: resume it without this decision$next.",
            ended,
        )
    }

    /** True when [store] no longer has a run on the way from [link] to the one that asked for the approval of [alias]. */
    private suspend fun goneBelow(store: ExecutionStore, link: ParentLink, alias: String): Boolean {
        val child = store.loadRun(link.childId) ?: return true
        val asked = link.aliases[alias] ?: return false
        val next = linkOf(child)?.takeIf { asked in it.aliases } ?: return false
        return goneBelow(store, next, asked)
    }

    /**
     * The checks of [decide] for the approvals of run [stored] itself, and the steps that record the decisions once all
     * passed. A finished run takes no decision, but one recorded before it finished still counts as applied.
     */
    private suspend fun prepareOwn(
        store: ExecutionStore,
        stored: StoredRun,
        decisions: List<ApprovalDecision>,
    ): List<suspend () -> Unit> {
        val runId = stored.run.runId
        fun same(recorded: ApprovalRecord?, decision: ApprovalDecision, edit: JsonObject?): Boolean =
            recorded != null && recorded.decidedBy == decision.decidedBy && recorded.editedArguments == edit &&
                recorded.state == if (decision.approved) ApprovalState.Approved else ApprovalState.Denied
        val checked = decisions.mapNotNull { decision ->
            val approval = store.loadApproval(runId, decision.approvalId) ?: throw KaitConfigurationException(
                NO_SUCH_APPROVAL,
                "Run '$runId' has no approval '${decision.approvalId}', so none of the decisions passed was recorded and " +
                    "nothing ran. Decide only the approvals pendingApprovals lists for this run; when it lists none, " +
                    "resume the run without a decision.",
            )
            val edit = decision.arguments?.takeIf { canonicalArgumentsHash(it) != approval.binding.argumentsHash }
            if (stored.run.status == RunStatus.Finished) {
                if (same(approval, decision, edit)) return@mapNotNull null
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version, approvalId = decision.approvalId,
                )
            }
            val declared = toolsByName[approval.binding.toolName]?.approval ?: throw changedSetup(
                runId,
                "approval '${decision.approvalId}' is for tool '${approval.binding.toolName}', which this agent does " +
                    "not declare with requireApproval",
            )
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
        return checked.map { (decision, declared, edit) -> suspend { recordOne(store, runId, decision, declared, edit) } }
    }

    /** Records one checked [decision]; the same decision recorded before counts as applied. */
    private suspend fun recordOne(
        store: ExecutionStore,
        runId: String,
        decision: ApprovalDecision,
        declared: ToolApproval<*, *>,
        edit: JsonObject?,
    ) {
        fun same(recorded: ApprovalRecord?): Boolean =
            recorded != null && recorded.decidedBy == decision.decidedBy && recorded.editedArguments == edit &&
                recorded.state == if (decision.approved) ApprovalState.Approved else ApprovalState.Denied
        try {
            val note = decision.note
            if (edit == null && note == null) {
                store.decideApproval(runId, decision.approvalId, decision.approved, decision.decidedBy) { pending, by ->
                    declared.accepts(pending, by)
                }
                return
            }
            val pending = store.loadApproval(runId, decision.approvalId)
            if (pending?.state == ApprovalState.Pending && !declared.accepts(pending, decision.decidedBy)) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.ApproverRefused, approvalId = decision.approvalId)
            }
            if (note != null) {
                store.decideApproval(runId, decision.approvalId, decision.approved, decision.decidedBy, note, edit)
            } else if (edit != null) {
                store.approveWithArguments(runId, decision.approvalId, edit, decision.decidedBy)
            }
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.ApprovalDecided || !same(store.loadApproval(runId, decision.approvalId))) {
                throw e
            }
        }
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

/** The code of a decision for an approval its run does not have, or no longer waits for. */
private const val NO_SUCH_APPROVAL: String = "KAIT-E139"

/**
 * True when run [runId] is reachable only through its root run: a child run's id, unless it names a format 2 turn, which an
 * earlier version may have started under such an id, or the turn of a run scope's step, whose approvals are its own: the
 * scope's run is no turn that could show them.
 */
internal fun childOnly(runId: String, stored: StoredRun): Boolean =
    isChildRunId(runId) && !TurnCheckpoint.isLegacy(stored.run.state) && TurnCheckpoint.scopeStepOf(stored.run.state) == null

/** This decision for approval [approvalId] instead: the same verdict, decider, message, arguments and note. */
private fun ApprovalDecision.forApproval(approvalId: String): ApprovalDecision {
    val edited = arguments
    val said = message ?: "Rejected."
    val kept = note
    return when {
        kept == null && !approved -> ApprovalDecision.reject(approvalId, decidedBy, said)
        kept == null && edited != null -> ApprovalDecision.approve(approvalId, decidedBy, edited)
        kept == null -> ApprovalDecision.approve(approvalId, decidedBy)
        !approved -> ApprovalDecision.reject(approvalId, decidedBy, said, kept)
        edited != null -> ApprovalDecision.approve(approvalId, decidedBy, edited, kept)
        else -> ApprovalDecision.approve(approvalId, decidedBy, kept)
    }
}

internal fun noTurnStore(call: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E220",
    "$call needs an execution store to keep a turn that pauses for a person, but this agent has none, so nothing " +
        "ran. Set executionStore = InMemoryExecutionStore() in createAgent { } for one process, or a " +
        "JdbcExecutionStore to resume in another.",
)
