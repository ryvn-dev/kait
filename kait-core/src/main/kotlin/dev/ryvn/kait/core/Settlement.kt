@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** What happened to the handler of one managed tool call, and the [outcome] that alone gives the call, if any. */
internal enum class HandlerEnd(val outcome: ToolCallOutcome?) {
    NotCalled(null),

    /** It was not called, but the store may hold its start. */
    StartMayStand(ToolCallOutcome.Unknown),
    Returned(ToolCallOutcome.Completed),

    /** It failed; when the tool writes, it said that nothing took effect. */
    FailedNothingDone(ToolCallOutcome.Failed),
    Refused(ToolCallOutcome.Rejected),
    OutcomeUnknown(ToolCallOutcome.Unknown),
    Cancelled(ToolCallOutcome.Cancelled),

    /** The middleware around it ended first. */
    StillRunning(null),
}

/** Whether the end of a call is kept where a later reader looks for it: its step, or the run's record when it has none. */
internal enum class StoredEnd {
    NoStore,

    /** Nothing ran, or how it ended is not known, so a store holds no end. */
    NothingToStore,
    Stored,

    /** The store did not take it. */
    Lost,
}

/** Who is told how a call ended. */
internal enum class Reader { Stream, Listener, Model }

/**
 * What is known of one managed tool call when it is over: whether its tool [writes], whether its start was recorded in
 * a step of its own ([hasStep]), and what the middleware around the [handler] came to, an [answer] or a [failure].
 * [refused] says that the gate, or a check before it, turned the call down, and [expired] that the failure is an
 * approval that expired before the handler was called.
 */
internal class CallFacts(
    val operationId: String,
    val writes: Boolean,
    val hasStep: Boolean,
    val reachedMiddleware: Boolean,
    val handler: HandlerEnd,
    val answer: ToolResult?,
    val failure: Throwable?,
    val refused: Boolean = false,
    val expired: Boolean = false,
) {
    init {
        require(answer != null || failure != null) { "A tool call that is over has an answer or a failure." }
    }

    /** These facts of a call that then failed with [later]. */
    fun failed(later: Throwable): CallFacts = CallFacts(
        operationId, writes, hasStep, reachedMiddleware, handler, answer, firstFailure(failure, later), refused, expired,
    )
}

/** How one managed tool call ended. Built once, by [settle]; everyone in [hears] is told by copying it. */
internal class Settlement(
    val operationId: String,
    val handler: HandlerEnd,
    val stored: StoredEnd,
    val outcome: ToolCallOutcome,
    val isError: Boolean,
    val text: String,
    val failure: Throwable?,
    val hears: Set<Reader>,
) {
    /** Whether a middleware answered the call in place of its handler. */
    val answeredWithoutHandler: Boolean
        get() = failure == null && (handler == HandlerEnd.NotCalled || handler == HandlerEnd.StartMayStand)

    /** What the model reads of the call, whose id is [callId]. */
    fun result(callId: String): ToolResult = ToolResult(callId, text, isError).withOutcome(outcome)

    /** What the stream sends of [call]. */
    fun event(call: ToolCall): AgentEvent.ToolFinished = AgentEvent.ToolFinished(call.id, call.name, text, isError, outcome)

    /** This settlement of a call whose run then stops with [later], because a copy of it could not be stored: the outcome stands. */
    fun failed(later: Throwable): Settlement = if (failure != null) {
        this
    } else {
        Settlement(operationId, handler, stored, outcome, isError = true, errorText(later), later, hears - Reader.Model)
    }
}

/** [first] with [later], thrown after it, suppressed; [later] when there is no first or only it is fatal. */
internal fun firstFailure(first: Throwable?, later: Throwable): Throwable = when {
    first == null || first === later -> later
    isFatal(later) && !isFatal(first) -> later.apply { addSuppressed(first) }
    else -> first.apply { addSuppressed(later) }
}

private fun errorText(failure: Throwable): String = "Error: ${failure.message ?: failure::class.simpleName}"

/** How a call of [facts] ended, whose end the store kept as [stored] says. */
internal fun settle(facts: CallFacts, stored: StoredEnd): Settlement {
    val outcome = settledOutcome(facts, stored)
    val failure = facts.failure
    val answer = facts.answer
    val ownsFlag = outcome == ToolCallOutcome.Unknown || (facts.writes && facts.handler.outcome != null)
    return Settlement(
        operationId = facts.operationId,
        handler = facts.handler,
        stored = stored,
        outcome = outcome,
        isError = failure != null || if (ownsFlag) outcome != ToolCallOutcome.Completed else answer?.isError == true,
        text = when {
            failure == null -> answer?.text.orEmpty()
            facts.expired -> approvalExpiredText((failure as? ExecutionConflictException)?.approvalId)
            else -> errorText(failure)
        },
        failure = failure,
        hears = buildSet {
            add(Reader.Stream)
            if (facts.reachedMiddleware && (facts.writes || outcome == ToolCallOutcome.Unknown || !plainCancellation(failure))) add(Reader.Listener)
            if (failure == null) add(Reader.Model)
        },
    )
}

private fun settledOutcome(facts: CallFacts, stored: StoredEnd): ToolCallOutcome {
    val ran = facts.handler.outcome
    return when {
        stored == StoredEnd.Lost -> if (facts.writes || facts.hasStep) ToolCallOutcome.Unknown else ToolCallOutcome.Failed
        ran == ToolCallOutcome.Unknown || (facts.handler == HandlerEnd.StillRunning && facts.writes) -> ToolCallOutcome.Unknown
        facts.handler == HandlerEnd.NotCalled && (facts.refused || facts.expired) -> ToolCallOutcome.Rejected
        ran != null && facts.writes ->
            // A cancelled write is known to have ended only where a store can show it.
            if (facts.failure is CancellationException && stored != StoredEnd.Stored) ToolCallOutcome.Unknown else ran
        ran != null -> {
            // Rejected says that the handler never ran or refused the call itself, which no middleware can say later.
            val told = facts.answer?.outcome?.takeIf { facts.failure == null } ?: refusalOutcome(facts.failure)
            if (told == ToolCallOutcome.Rejected && facts.handler != HandlerEnd.Refused) ToolCallOutcome.Failed else told
        }
        else -> facts.answer?.outcome?.takeIf { facts.failure == null } ?: refusalOutcome(facts.failure)
    }
}

/** The outcome that [failure] gives a call whose handler does not decide it. */
private fun refusalOutcome(failure: Throwable?): ToolCallOutcome = when (failure) {
    is CancellationException -> ToolCallOutcome.Cancelled
    is UnknownToolOutcomeException -> ToolCallOutcome.Unknown
    is ToolDeniedException, is LimitExceededException -> ToolCallOutcome.Rejected
    else -> ToolCallOutcome.Failed
}

/** Whether [failure] is a cancellation of the run that no time limit made. */
private fun plainCancellation(failure: Throwable?): Boolean =
    failure is CancellationException && failure !is TimeoutCancellationException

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
 * Applied to what every `wrapToolCall` layer returns, so an outer middleware, such as a listener, sees it too.
 * The runtime owns the outcome of a call that ran: [returned] keeps the text `wrapToolCall` middleware gave it,
 * but an [executed] `Unknown` stays `Unknown`, and a write keeps the outcome it [executed] with, its error flag
 * following it. A read's flag and outcome are middleware's to change; a call that never ran keeps [returned].
 */
internal fun settleToolResult(returned: ToolResult, executed: ToolCallOutcome?, writes: Boolean): ToolResult = when {
    executed == null -> returned
    executed == ToolCallOutcome.Unknown -> returned.withIsError(true).withOutcome(ToolCallOutcome.Unknown)
    writes -> returned.withIsError(executed != ToolCallOutcome.Completed).withOutcome(executed)
    else -> returned
}
