@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult

/** Whether a call's failures come back as tool results the model reads, or are thrown to the caller. */
internal enum class ToolFailureMode { Return, Throw }

/** Where a run scope's tool port call ran: a run without an execution store, or one with it outside or inside a durable step. */
internal enum class ToolPortPlace { Volatile, StoredOutsideStep, StoredInStep }

/** Whether the model reply that made a call was complete or cut off by its output limit. */
internal enum class ToolCallReply { Complete, Truncated }

/** Who made a tool call, which decides how its failures surface and what it is refused. */
internal sealed interface ToolCallOrigin {
    /** The agent loop's model, failing as the agent's `throwOnToolError` says. */
    class Loop(val failures: ToolFailureMode) : ToolCallOrigin

    /** A run scope's tool port, at [place], from a model reply that was [reply]. */
    class Port(val place: ToolPortPlace, val reply: ToolCallReply) : ToolCallOrigin

    /** A run scope's `callAfterApproval`. */
    data object ApprovedPort : ToolCallOrigin
}

/** Where a call stands: call [index] of the reply of model step [step]. */
internal data class CallPosition(val step: Int, val index: Int)

/** How a call that passed the gate reaches its handler. */
internal sealed interface ToolDispatch {
    /**
     * Straight to the handler. For a call of a turn, [keep] records the end of a read whose message alone would lose some
     * of what it returned, in a step that has no start; null for any other call.
     */
    class Direct(val keep: (suspend (ToolEnd) -> Unit)? = null) : ToolDispatch

    /** Through the approval runtime, which [beforeRun] asks once the gate let the call through. */
    class Approval(val beforeRun: suspend (ToolCallRequest) -> ApprovalStep) : ToolDispatch

    /**
     * As a turn's recorded write, whose start [onHandler] records under a lease when the handler is entered, null when it
     * was refused there, and whose end [onEnd] records when the handler completed, or said nothing took effect. With [unasked], the turn keeps that
     * its tool's `onlyWhen` needed no person for the call, so it runs without an approval.
     */
    class Recorded(
        val unasked: Boolean,
        val onHandler: suspend (ToolCallRequest, StepStart) -> LeaseDeadline?,
        val onEnd: suspend (ToolEnd) -> Unit,
    ) : ToolDispatch

    /**
     * To a child agent, which [delegate] runs or reads back as a child run in place of the tool's handler, once and
     * with no retry; what it throws reaches the turn unchanged. The run's record shows the call under [ids] until it
     * reaches the child. From there on, and for a call a resume makes again ([resumed]), [keep] stores how the call ended
     * before anyone is told, and says what they are told; null when the call has not ended, because its turn stays open
     * over it. A call whose child run exists and has started all its work ([authorized]) passed the gate for it, which
     * is not asked again.
     */
    class Child(
        val ids: CallIds,
        val resumed: Boolean,
        val authorized: Boolean,
        val keep: suspend (Settlement) -> Settlement?,
        val delegate: suspend (ToolCallRequest) -> ToolResult,
    ) : ToolDispatch
}

/**
 * One tool call to run: [call] with [context] under [operationId] at [position], from [origin], offered [visible] tools
 * (null: no request offered any, so there is no offer check), its events sent to [emit], reaching its handler by
 * [dispatch]. [edit] is the approval whose changed arguments [call] carries. [recordedAs] is the stored step that
 * records the call, when one does, under which a run record shows it. Built only by [loop], [port] and [approvedPort],
 * which allow the combinations that exist.
 */
internal class ToolInvocation<C> private constructor(
    val call: ToolCall,
    val context: C,
    val operationId: String,
    val position: CallPosition?,
    val origin: ToolCallOrigin,
    val visible: Set<String>?,
    val emit: (suspend (AgentEvent) -> Unit)?,
    val dispatch: ToolDispatch,
    val edit: ApprovalRecord?,
    val recordedAs: StepKey?,
) {
    /** The private key a run record maps to the call's operation alias: its step's, or its own operation id's. */
    val recordSource: String get() = recordedAs?.let(::stepSource) ?: "call:$operationId"

    val throwsErrors: Boolean get() = (origin as? ToolCallOrigin.Loop)?.failures == ToolFailureMode.Throw

    val recordsInterruptedWrite: Boolean get() = origin is ToolCallOrigin.Port

    val refusesUndeclaredWrite: Boolean get() = (origin as? ToolCallOrigin.Port)?.place == ToolPortPlace.StoredOutsideStep

    val fromTruncatedReply: Boolean get() = (origin as? ToolCallOrigin.Port)?.reply == ToolCallReply.Truncated

    val beforeRun: (suspend (ToolCallRequest) -> ApprovalStep)? get() = (dispatch as? ToolDispatch.Approval)?.beforeRun

    val onHandler: (suspend (ToolCallRequest, StepStart) -> LeaseDeadline?)? get() = (dispatch as? ToolDispatch.Recorded)?.onHandler

    val onEnd: (suspend (ToolEnd) -> Unit)? get() = (dispatch as? ToolDispatch.Recorded)?.onEnd

    val keepsRead: (suspend (ToolEnd) -> Unit)? get() = (dispatch as? ToolDispatch.Direct)?.keep

    val unasked: Boolean get() = (dispatch as? ToolDispatch.Recorded)?.unasked == true

    companion object {
        fun <C> loop(
            call: ToolCall,
            context: C,
            operationId: String,
            position: CallPosition,
            failures: ToolFailureMode,
            visible: Set<String>?,
            emit: (suspend (AgentEvent) -> Unit)?,
            dispatch: ToolDispatch = ToolDispatch.Direct(),
            edit: ApprovalRecord? = null,
            recordedAs: StepKey? = null,
        ): ToolInvocation<C> =
            ToolInvocation(call, context, operationId, position, ToolCallOrigin.Loop(failures), visible, emit, dispatch, edit, recordedAs)

        fun <C> port(
            call: ToolCall,
            context: C,
            operationId: String,
            position: CallPosition,
            place: ToolPortPlace,
            reply: ToolCallReply,
            visible: Set<String>?,
            emit: (suspend (AgentEvent) -> Unit)?,
        ): ToolInvocation<C> = ToolInvocation(
            call, context, operationId, position, ToolCallOrigin.Port(place, reply), visible, emit, ToolDispatch.Direct(), null, null,
        )

        fun <C> approvedPort(
            call: ToolCall,
            context: C,
            step: StepKey,
            beforeRun: suspend (ToolCallRequest) -> ApprovalStep,
        ): ToolInvocation<C> = ToolInvocation(
            call, context, call.id, null, ToolCallOrigin.ApprovedPort, null, null, ToolDispatch.Approval(beforeRun), null, step,
        )
    }
}
