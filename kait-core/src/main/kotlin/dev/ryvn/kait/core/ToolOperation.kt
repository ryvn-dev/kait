@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** Where one managed tool call is; a [terminal] state never changes again. */
internal enum class OperationState(val terminal: Boolean) {
    Proposed(false),
    Denied(true),
    AwaitingApproval(false),
    Rejected(true),
    Expired(true),
    Authorized(false),
    Substituted(true),
    Executing(false),
    Confirmed(true),
    Failed(true),
    Unknown(true),
    Cancelled(true),
}

internal enum class OperationEvent {
    /** Refused before the gate: arguments that are not JSON, an unknown tool, a truncated reply, a tool not offered. */
    Refused,
    GateDenied,
    GateAllowed,

    /** The gate allowed a call that runs only after a person approved it. */
    ApprovalNeeded,
    ApprovalGranted,

    /** A person approved the call with other arguments, and the call runs with them. */
    ApprovalEdited,
    ApprovalDenied,
    ApprovalExpired,

    /** The step's recorded result was read back instead of running the call. */
    ReplayedCompleted,
    ReplayedFailed,
    ReplayedRejected,
    HandlerCalled,

    /** A wrapToolCall middleware returned without calling its handler. */
    AnsweredWithoutHandler,

    /** The call ended with this outcome: the one its result carries, or the one a throw is classified as. */
    EndedCompleted,
    EndedFailed,
    EndedRejected,
    EndedUnknown,
    EndedCancelled,
}

/**
 * One allowed move. [breaksOrder] marks a move against the order every other move keeps, that a call ends Failed or
 * Unknown only after Executing and Denied only before it; the runtime makes these moves and they are kept as they are.
 */
internal class OperationTransition(
    val from: OperationState,
    val event: OperationEvent,
    val to: OperationState,
    val breaksOrder: Boolean = false,
)

internal val operationTransitions: List<OperationTransition> = run {
    fun move(from: OperationState, event: OperationEvent, to: OperationState, breaksOrder: Boolean = false) =
        OperationTransition(from, event, to, breaksOrder)
    listOf(
        move(OperationState.Proposed, OperationEvent.Refused, OperationState.Denied),
        move(OperationState.Proposed, OperationEvent.GateDenied, OperationState.Denied),
        move(OperationState.Proposed, OperationEvent.GateAllowed, OperationState.Authorized),
        move(OperationState.Proposed, OperationEvent.ApprovalNeeded, OperationState.AwaitingApproval),
        move(OperationState.Proposed, OperationEvent.EndedCancelled, OperationState.Cancelled),
        move(OperationState.Proposed, OperationEvent.EndedFailed, OperationState.Failed, breaksOrder = true),
        move(OperationState.Proposed, OperationEvent.EndedUnknown, OperationState.Unknown, breaksOrder = true),
        move(OperationState.AwaitingApproval, OperationEvent.ApprovalGranted, OperationState.Authorized),
        move(OperationState.AwaitingApproval, OperationEvent.ApprovalEdited, OperationState.Authorized),
        move(OperationState.AwaitingApproval, OperationEvent.ApprovalDenied, OperationState.Rejected),
        move(OperationState.AwaitingApproval, OperationEvent.ApprovalExpired, OperationState.Expired),
        move(OperationState.AwaitingApproval, OperationEvent.ReplayedCompleted, OperationState.Confirmed),
        move(OperationState.AwaitingApproval, OperationEvent.ReplayedFailed, OperationState.Failed),
        move(OperationState.AwaitingApproval, OperationEvent.ReplayedRejected, OperationState.Rejected),
        move(OperationState.AwaitingApproval, OperationEvent.EndedCancelled, OperationState.Cancelled),
        move(OperationState.AwaitingApproval, OperationEvent.EndedFailed, OperationState.Failed, breaksOrder = true),
        move(OperationState.AwaitingApproval, OperationEvent.EndedUnknown, OperationState.Unknown, breaksOrder = true),
        move(OperationState.Authorized, OperationEvent.HandlerCalled, OperationState.Executing),
        move(OperationState.Authorized, OperationEvent.AnsweredWithoutHandler, OperationState.Substituted),
        move(OperationState.Authorized, OperationEvent.ApprovalExpired, OperationState.Expired),
        move(OperationState.Authorized, OperationEvent.EndedRejected, OperationState.Denied),
        move(OperationState.Authorized, OperationEvent.EndedCancelled, OperationState.Cancelled),
        move(OperationState.Authorized, OperationEvent.EndedFailed, OperationState.Failed, breaksOrder = true),
        move(OperationState.Authorized, OperationEvent.EndedUnknown, OperationState.Unknown, breaksOrder = true),
        move(OperationState.Executing, OperationEvent.EndedCompleted, OperationState.Confirmed),
        move(OperationState.Executing, OperationEvent.EndedFailed, OperationState.Failed),
        move(OperationState.Executing, OperationEvent.EndedUnknown, OperationState.Unknown),
        move(OperationState.Executing, OperationEvent.EndedCancelled, OperationState.Cancelled),
        move(OperationState.Executing, OperationEvent.EndedRejected, OperationState.Denied, breaksOrder = true),
    )
}

private val transitionsByMove: Map<Pair<OperationState, OperationEvent>, OperationTransition> =
    operationTransitions.associateBy { it.from to it.event }

/** The state [event] moves [state] to; an [IllegalStateException] for a move the table does not allow. */
internal fun transition(state: OperationState, event: OperationEvent): OperationState =
    transitionsByMove[state to event]?.to
        ?: throw IllegalStateException("A tool call in state $state cannot take event $event: the transition table has no such move.")

/** The stable outcome a call reports in [state]: null while it is not over, and for Substituted, whose outcome is the middleware's. */
internal fun outcomeOf(state: OperationState): ToolCallOutcome? = when (state) {
    OperationState.Denied, OperationState.Rejected, OperationState.Expired -> ToolCallOutcome.Rejected
    OperationState.Confirmed -> ToolCallOutcome.Completed
    OperationState.Failed -> ToolCallOutcome.Failed
    OperationState.Unknown -> ToolCallOutcome.Unknown
    OperationState.Cancelled -> ToolCallOutcome.Cancelled
    OperationState.Proposed, OperationState.AwaitingApproval, OperationState.Authorized, OperationState.Executing,
    OperationState.Substituted -> null
}

/** The event that ends a call with [outcome]. */
internal fun endedWith(outcome: ToolCallOutcome): OperationEvent = when (outcome) {
    ToolCallOutcome.Completed -> OperationEvent.EndedCompleted
    ToolCallOutcome.Failed -> OperationEvent.EndedFailed
    ToolCallOutcome.Rejected -> OperationEvent.EndedRejected
    ToolCallOutcome.Unknown -> OperationEvent.EndedUnknown
    ToolCallOutcome.Cancelled -> OperationEvent.EndedCancelled
}

/** The event for a recorded result with [outcome] read back; a record holds only Completed, Failed or Rejected. */
internal fun replayedWith(outcome: ToolCallOutcome): OperationEvent = when (outcome) {
    ToolCallOutcome.Completed -> OperationEvent.ReplayedCompleted
    ToolCallOutcome.Failed -> OperationEvent.ReplayedFailed
    ToolCallOutcome.Rejected -> OperationEvent.ReplayedRejected
    ToolCallOutcome.Unknown, ToolCallOutcome.Cancelled ->
        throw IllegalStateException("A recorded result is never $outcome: the transition table has no replay for it.")
}

/**
 * What the tool's own run ended in when its handler threw [error]: null when the throw did not come from running the
 * tool (a misused handler, KAIT-E119 or KAIT-E120) or is fatal to a read, so the call's own rules apply. A write that
 * a fatal error ended may have taken effect first.
 */
internal fun handlerThrewOutcome(error: Throwable, writes: Boolean): ToolCallOutcome? = when {
    error is KaitConfigurationException -> null
    isFatal(error) -> if (writes) ToolCallOutcome.Unknown else null
    error is UnknownToolOutcomeException -> ToolCallOutcome.Unknown
    error is CancellationException -> if (writes) ToolCallOutcome.Unknown else ToolCallOutcome.Cancelled
    error is ToolDeniedException -> ToolCallOutcome.Rejected
    else -> ToolCallOutcome.Failed
}

/**
 * The outcome of a call that threw [error]: Unknown once the tool's own run was ([ran]), and for a cancelled write,
 * unless its own step still records what it [ran] with ([ownStep]); Cancelled for a cancelled read; a write that ran
 * keeps what it [ran] with; a denial, or a call limit reached before the handler was called, is Rejected; anything
 * else is Failed.
 */
internal fun thrownOutcome(
    error: Throwable,
    writes: Boolean,
    ran: ToolCallOutcome?,
    handlerCalled: Boolean,
    ownStep: Boolean,
): ToolCallOutcome =
    when {
        ran == ToolCallOutcome.Unknown -> ToolCallOutcome.Unknown
        error is CancellationException && writes -> ran?.takeIf { ownStep } ?: ToolCallOutcome.Unknown
        error is CancellationException -> ToolCallOutcome.Cancelled
        ran != null && writes -> ran
        error is UnknownToolOutcomeException -> ToolCallOutcome.Unknown
        error is ToolDeniedException -> ToolCallOutcome.Rejected
        error is LimitExceededException && !handlerCalled -> ToolCallOutcome.Rejected
        else -> ToolCallOutcome.Failed
    }

/**
 * The event a call in [state] that threw [error], classified as [outcome], takes. An approval found expired while it
 * was read, or where the handler is called, ends the call Expired.
 */
internal fun thrownEvent(state: OperationState, error: Throwable, outcome: ToolCallOutcome): OperationEvent =
    if ((state == OperationState.AwaitingApproval || state == OperationState.Authorized) &&
        error is ExecutionConflictException && error.reason == ExecutionConflictReason.ApprovalExpired
    ) {
        OperationEvent.ApprovalExpired
    } else {
        endedWith(outcome)
    }

/** One move a tool call made: from a state, by an event, to the state [transition] gives. */
internal class OperationMove(val from: OperationState, val event: OperationEvent, val to: OperationState)

/**
 * The state of one managed tool call, moved only through [transition]. Each move is kept, after it was made, until
 * [takeMoves] hands it to the run record.
 */
internal class ToolOperation {
    private val current = AtomicReference(OperationState.Proposed)
    private val moves = java.util.concurrent.ConcurrentLinkedQueue<OperationMove>()

    val state: OperationState get() = current.get()

    fun on(event: OperationEvent): OperationState {
        while (true) {
            val from = current.get()
            val to = transition(from, event)
            if (current.compareAndSet(from, to)) {
                moves.add(OperationMove(from, event, to))
                return to
            }
        }
    }

    /** Moves the call by [event] to a state with a fixed outcome, and returns that outcome. */
    fun end(event: OperationEvent): ToolCallOutcome =
        on(event).let { outcomeOf(it) ?: throw IllegalStateException("Event $event leaves a tool call in $it, which has no outcome.") }

    /** Moves an Authorized call to Executing; false, and no move, for a call in any other state. */
    fun startHandler(): Boolean = current.compareAndSet(OperationState.Authorized, OperationState.Executing).also { moved ->
        if (moved) moves.add(OperationMove(OperationState.Authorized, OperationEvent.HandlerCalled, OperationState.Executing))
    }

    /** The moves made since the last call, oldest first. */
    fun takeMoves(): List<OperationMove> = generateSequence { moves.poll() }.toList()

    /** Ends a call whose wrapToolCall chain returned [outcome]: Substituted when its handler never ran. */
    fun settle(outcome: ToolCallOutcome): OperationState =
        on(if (state == OperationState.Authorized) OperationEvent.AnsweredWithoutHandler else endedWith(outcome))
}

/** The table as a Mermaid state diagram; moves that break the order are labelled with an asterisk. */
internal fun operationStateDiagram(): String = buildString {
    appendLine("stateDiagram-v2")
    appendLine("    [*] --> ${OperationState.Proposed}")
    for (move in operationTransitions) {
        val label = if (move.breaksOrder) "${move.event} *" else "${move.event}"
        appendLine("    ${move.from} --> ${move.to}: $label")
    }
    for (state in OperationState.entries.filter { it.terminal }) appendLine("    $state --> [*]")
}
