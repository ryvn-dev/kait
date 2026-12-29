package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import java.io.InputStream

/**
 * Experimental: runs one turn as [Agent.invoke] does, under the stable [runId]. It never completes over a write whose
 * outcome is unknown: it throws ExecutionConflictException (KAIT-E126, `StepOutcomeUnknown`) naming the step. Ask the
 * other system, reconcile the step, then [resume].
 *
 * It returns [Turn.Completed] with the result `invoke` would return, or [Turn.AwaitingApproval] when a model step calls
 * a write tool declared with `requireApproval`. Then that step's reads run, none of its writes runs, and every approval
 * it needs is requested and listed; [resume] continues the turn, in this process or another one with the same execution
 * store, for the same [owner]. Needs the agent's execution store (KAIT-E220 without one), and an [owner] when the agent
 * has a tool declared with `requireApproval` or a child agent (KAIT-E222 without one); a [runId] already used throws
 * ExecutionConflictException (KAIT-E126). Kait does not authenticate anyone: [owner] must come from the application's
 * authenticated context. It has no default: `owner = null` says that the turn belongs to no one, and then anyone who can
 * call [resume] with its run id continues it and has its recorded results read back.
 *
 * A write whose earlier request is not settled is not sent: when an earlier model step of this turn called the same tool
 * with the same arguments, or that step or another run that is not finished called it under the same key of the tool's
 * `idempotencyKey` function, whatever its other arguments are. The model reads that the earlier request is being checked,
 * `onToolRejected` hooks get a [ToolDeniedException] that names its run and step, and once that step is reconciled the write
 * can be sent. A call that a person approved is sent all the same, and a store without `listRuns` (KAIT-E245) finds no other
 * run.
 *
 * Over a write whose outcome is unknown the model's answer after that write is neither returned nor saved. The turn
 * throws at once, while the other system may still be working on the call, so a first "not found" there is not yet an
 * answer. A turn whose run was asked to stop, by [requestStop] or `stopRun`, starts nothing more and returns
 * [Turn.Stopped]. A runtime that does not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.start(
    message: String,
    context: C,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Turn = experimentalCalls.start(message, context, runId, conversationId, owner)

/**
 * Experimental: [start] for a message with files; see [UserInput]. It never completes over a write whose outcome is
 * unknown: it throws KAIT-E126 (`StepOutcomeUnknown`) naming the step.
 *
 * The files are checked and saved under [runId] before the turn is created, so one that is refused throws KAIT-E150 and
 * there is no turn. The turn keeps their references: a [resume], in this process or another one with the same stores,
 * sends the files again. A turn with files that has not asked its model yet can be resumed only by a version of Kait that
 * takes files with a message; an earlier one refuses it with KAIT-E138.
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.start(
    input: UserInput,
    context: C,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Turn =
    if (input.files.isEmpty()) {
        start(input.text, context, runId, conversationId, owner)
    } else {
        experimentalCalls.start(input, context, runId, conversationId, owner)
    }

/**
 * Experimental: continues the paused turn [runId] of [owner] after recording [decisions] in the execution store. A write
 * whose outcome is unknown is never run again: it throws ExecutionConflictException (KAIT-E126, `StepOutcomeUnknown`)
 * naming the step until you reconcile it.
 *
 * Each decision is final and checked by the tool's approver rule (ExecutionConflictException otherwise). A decision for an
 * approval the turn does not have, or no longer waits for because the child agent's work that asked for it has ended,
 * throws KaitConfigurationException (KAIT-E139) and changes nothing: resume without it. A run the store does
 * not have, or one started for another owner, throws ExecutionConflictException with reason `RunNotFound`, the same
 * for both. While an approval of the paused
 * step is still pending, nothing runs and the turn is [Turn.AwaitingApproval] again. Otherwise the step's writes run
 * in call order, after its reads: each approved one starts once (its attempts follow the tool's retry policy), a
 * rejected one returns its rejection message to the model, an expired one its expiry, and the turn goes on as
 * [start] does, [Turn.Stopped] included. A write whose start was recorded but not its end is never run
 * again: while its owner's lease is live the call throws ExecutionConflictException with reason `StepRunning`,
 * after it `StepOutcomeUnknown`, also when the model has answered since. Over a write this call made itself it throws
 * `StepOutcomeUnknown` at once, as [start] does. `RunRecords.runRecord` says what happened to
 * the run and what to do next. [context] is the requester's, as [start] took it: with the approver's, a call that has
 * not started throws reason `ApprovalBindingMismatch`. A runtime that does not run turns throws KAIT-E219.
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.resume(
    runId: String,
    context: C,
    owner: TurnOwner?,
    vararg decisions: ApprovalDecision,
): Turn = experimentalCalls.resume(runId, context, owner, *decisions)

/**
 * Experimental: the streaming form of [start]: the run's events as [TurnEvent.Progress], then one [Turn], the last
 * item, instead of `AgentEvent.Completed`. A write tool's handler starts only after the collector took its
 * `ToolStarted`, as in [Agent.stream]. A runtime that does not run turns throws KAIT-E219 when collected.
 */
@ExperimentalKaitApi
public fun <C> Agent<C>.streamTurn(
    message: String,
    context: C,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Flow<TurnEvent> = experimentalCalls.streamTurn(message, context, runId, conversationId, owner)

/** Experimental: the streaming form of [start] for a message with files; see [UserInput]. A file that is refused fails the flow with KAIT-E150. */
@ExperimentalKaitApi
public fun <C> Agent<C>.streamTurn(
    input: UserInput,
    context: C,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Flow<TurnEvent> =
    if (input.files.isEmpty()) {
        streamTurn(input.text, context, runId, conversationId, owner)
    } else {
        experimentalCalls.streamTurn(input, context, runId, conversationId, owner)
    }

/**
 * Experimental: the streaming form of [resume]: records [decisions] as [resume] does when collected, then sends the
 * resumed run's events as [TurnEvent.Progress] and one [Turn], the last item. Collect it once: collecting it again
 * resumes again. A runtime that does not run turns throws KAIT-E219 when collected.
 */
@ExperimentalKaitApi
public fun <C> Agent<C>.streamResume(
    runId: String,
    context: C,
    owner: TurnOwner?,
    vararg decisions: ApprovalDecision,
): Flow<TurnEvent> = experimentalCalls.streamResume(runId, context, owner, *decisions)

/**
 * Experimental: asks the turn [runId] of [owner] to stop, as `ExecutionStore.stopRun` of kait-core does for a caller who holds
 * the store, with the same owner check as [resume]; it may run in this process or another one. It returns the request in force:
 * [StopRequest.seen] says whether the turn came to it already, as one that waited does. Without [resumable] the turn is finished
 * where it stops; with it, [resume] goes on from there. [by] is who asks and [reason] why, both kept with the request alone.
 * A run the store does not have, or one started for another owner, throws ExecutionConflictException with reason `RunNotFound`,
 * the same for both, and a finished one that was never asked to stop `RunFinished`. A runtime that does not run turns throws
 * KAIT-E219, and a store that takes no requests KAIT-E252.
 */
@ExperimentalKaitApi
public suspend fun Agent<*>.requestStop(
    runId: String,
    owner: TurnOwner?,
    by: String,
    reason: String? = null,
    resumable: Boolean = false,
): StopRequest = experimentalCalls.requestStop(runId, owner, by, reason, resumable)

/**
 * Experimental: runs one turn that can pause for a person; see the `Agent.start` with a context. It never completes over a
 * write whose outcome is unknown: it throws KAIT-E126 (`StepOutcomeUnknown`) naming the step.
 */
@ExperimentalKaitApi
public suspend fun SimpleAgent.start(
    message: String,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Turn = experimentalCalls.start(message, Unit, runId, conversationId, owner)

/**
 * Experimental: runs one turn on a message with files; see the `Agent.start` with a [UserInput] and a context. It never
 * completes over a write whose outcome is unknown: it throws KAIT-E126 (`StepOutcomeUnknown`) naming the step.
 */
@ExperimentalKaitApi
public suspend fun SimpleAgent.start(
    input: UserInput,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Turn = start(input, Unit, runId, conversationId, owner)

/**
 * Experimental: continues a paused turn after recording [decisions]; see the `Agent.resume` with a context. A write whose
 * outcome is unknown is never run again: it throws KAIT-E126 (`StepOutcomeUnknown`) until you reconcile it.
 */
@ExperimentalKaitApi
public suspend fun SimpleAgent.resume(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): Turn =
    experimentalCalls.resume(runId, Unit, owner, *decisions)

/** Experimental: the streaming form of [start]; see the `Agent.streamTurn` with a context. */
@ExperimentalKaitApi
public fun SimpleAgent.streamTurn(
    message: String,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Flow<TurnEvent> = experimentalCalls.streamTurn(message, Unit, runId, conversationId, owner)

/** Experimental: the streaming form of [start] for a message with files; see the `Agent.streamTurn` with a [UserInput] and a context. */
@ExperimentalKaitApi
public fun SimpleAgent.streamTurn(
    input: UserInput,
    runId: String,
    conversationId: String? = null,
    owner: TurnOwner?,
): Flow<TurnEvent> = streamTurn(input, Unit, runId, conversationId, owner)

/** Experimental: the streaming form of [resume]; see the `Agent.streamResume` with a context. */
@ExperimentalKaitApi
public fun SimpleAgent.streamResume(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> =
    experimentalCalls.streamResume(runId, Unit, owner, *decisions)

/**
 * Experimental: opens file [id] of run [runId], a part of [AgentResult.files], for [owner]; close the stream. Null when
 * the file is no longer kept, was never there or belongs to a run of another owner: the three look alike. A turn started
 * with an owner is read only with that owner, and with null it is refused with KAIT-E222. A run that has no stored
 * owner, as one of `invoke` has none, is read with `owner = null` and guarded by its run id alone: check your own caller
 * before you pass one on.
 */
@ExperimentalKaitApi
public suspend fun <C> Agent<C>.openFile(runId: String, id: String, owner: TurnOwner?): InputStream? =
    experimentalCalls.openFile(runId, id, owner)
