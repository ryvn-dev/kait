package dev.ryvn.kait

/**
 * Experimental: the approvals the paused turn [runId] of [owner] still waits for, in call order: pending ones that
 * have not expired on the execution store's time, each with the call's arguments. It reads only and writes nothing.
 * A run the store does not have, or one started for another owner, throws ExecutionConflictException with reason
 * `RunNotFound`, the same for both; a finished run `RunFinished`. A runtime that does not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
    experimentalCalls.pendingApprovals(runId, owner)

/**
 * Experimental: records [decisions] for the paused turn [runId] of [owner] as `resume` does, with the same checks,
 * and returns the approvals it still waits for, as [pendingApprovals] does; it runs nothing and does not continue
 * the turn. An approval only moves the approval's state. A rejection also records the call's result at once, the
 * rejection with its message, so the message reaches the model when the turn is resumed later, in this process or
 * another one; that record moves the run's version. A runtime that does not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
    experimentalCalls.decide(runId, owner, *decisions)

/**
 * Experimental: the pending approvals of the paused turn [runId] that the tool's approver rule accepts [approver]
 * for, each with the call's arguments, for a person who is not the turn's owner. The turn is addressed by its run
 * id and [approvalId], one of its approvals, so a caller who knows neither cannot find it. The approver rule is
 * the only check: a run the store does not have, an approval id it does not have, and an [approver] the rule
 * accepts for none of that run's approvals throw ExecutionConflictException with reason `RunNotFound`, the same
 * for all three; a finished run such an approver may see throws `RunFinished`. Without a rule anyone may see it,
 * as anyone may decide. It writes nothing. A runtime that does not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
    experimentalCalls.pendingApprovalsFor(runId, approvalId, approver)

/**
 * Experimental: records [decisions] for the paused turn [runId] as [decide] does, for a person who is not the
 * turn's owner: all of them by one decider, each checked by the tool's approver rule. A run the store does not
 * have, an approval it does not have, and a decider the rule refuses for any of them throw
 * ExecutionConflictException with reason `RunNotFound`, the same for all three, and nothing is recorded. Returns
 * the approvals still pending that the rule accepts the decider for. A runtime that does not run turns throws
 * KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
    experimentalCalls.decideAsApprover(runId, *decisions)

/**
 * Experimental: the approval [reference] names, the reference [PendingApproval.reference] carries, read from this
 * agent's execution store; null for a reference the store did not issue or no longer keeps. It checks no approver
 * rule: an application resolves the reference, checks that the caller may reach the run it names, then passes the
 * run id and approval id to [pendingApprovalsFor] or [decideAsApprover], which ask the rule. A runtime that does
 * not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.approvalByReference(reference: String): ApprovalRecord? =
    experimentalCalls.approvalByReference(reference)
