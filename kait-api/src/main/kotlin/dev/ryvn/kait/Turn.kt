@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * Experimental: what one item of [Agent.streamTurn] and [Agent.streamResume] is: a [Progress] event of the run, or the
 * [Turn] that ends the flow, the last item. Only an agent runtime creates them.
 */
@ExperimentalKaitApi
public sealed interface TurnEvent {
    /**
     * One event of the run while it goes on: tokens and tool events, as [Agent.stream] sends them, but no `Completed`.
     * The events of a child agent's run come in the same flow, under the child run's own [AgentEvent.runId] and numbers.
     */
    public class Progress internal constructor(
        /** The event, of the run or of a child agent's run below it. */
        public val event: AgentEvent,
    ) : TurnEvent {
        override fun equals(other: Any?): Boolean = other is Progress && event == other.event

        override fun hashCode(): Int = event.hashCode()

        override fun toString(): String = "TurnEvent.Progress(event=$event)"
    }
}

/**
 * Experimental: how a call of [Agent.start] or [Agent.resume] ended: the turn [Completed] with the result `invoke` would
 * return, it is [AwaitingApproval] of a person, with nothing written by the paused step yet, or it [Stopped] because someone
 * asked it to. Only an agent runtime creates them.
 */
@ExperimentalKaitApi
public sealed class Turn : TurnEvent {
    /** Id of the run, as passed to [Agent.start]; [Agent.resume] continues it. */
    public abstract val runId: String

    /** The turn ended with [result], which is what `invoke` returns; the history was saved as `invoke` saves it. */
    public class Completed internal constructor(
        /** The result `invoke` would return. */
        public val result: AgentResult,
    ) : Turn() {
        override val runId: String get() = result.runId

        override fun equals(other: Any?): Boolean = other is Completed && result == other.result

        override fun hashCode(): Int = result.hashCode()

        override fun toString(): String = "Turn.Completed(result=$result)"
    }

    /**
     * The turn paused at a model step whose write tools need a person: [approvals] lists every approval that step
     * waits for, in call order. Decide each with `resume(runId, ..., ApprovalDecision.approve(...))` or
     * [ApprovalDecision.reject]; the step's reads have run, and none of its writes has. For the turn of a run scope's
     * [KaitRunScope.turnStep], record them with [Agent.decide] and open the run scope again.
     */
    public class AwaitingApproval internal constructor(
        override val runId: String,
        /** Every approval the paused step waits for, in the order of the model's tool calls. */
        public val approvals: List<PendingApproval>,
    ) : Turn() {
        /** Returns a copy with [runId] replaced. */
        public fun withRunId(runId: String): AwaitingApproval = AwaitingApproval(runId, approvals)

        /** Returns a copy with [approvals] replaced. */
        public fun withApprovals(approvals: List<PendingApproval>): AwaitingApproval = AwaitingApproval(runId, approvals)

        override fun equals(other: Any?): Boolean =
            other is AwaitingApproval && runId == other.runId && approvals == other.approvals

        override fun hashCode(): Int = listOf(runId, approvals).hashCode()

        override fun toString(): String = "Turn.AwaitingApproval(runId=$runId, approvals=$approvals)"
    }

    /**
     * The turn came to [request], which someone stored while it ran (`stopRun` of kait-core), and stopped there: a handler
     * that had started was left to end and its end is stored, and nothing started after it. There is no answer. The store's
     * `runStop` says what the run did and which calls never started.
     *
     * With [StopRequest.resumable], [Agent.resume] goes on from the same place. Otherwise the run is finished: no history was
     * saved and no afterAgent hook ran.
     */
    public class Stopped internal constructor(
        override val runId: String,
        /** The request the turn stopped for: who asked, why, and whether the turn can go on. */
        public val request: StopRequest,
    ) : Turn() {
        /** Returns a copy with [runId] replaced. */
        public fun withRunId(runId: String): Stopped = Stopped(runId, request)

        /** Returns a copy with [request] replaced. */
        public fun withRequest(request: StopRequest): Stopped = Stopped(runId, request)

        override fun equals(other: Any?): Boolean = other is Stopped && runId == other.runId && request == other.request

        override fun hashCode(): Int = listOf(runId, request).hashCode()

        override fun toString(): String = "Turn.Stopped(runId=$runId, request=$request)"
    }
}

/**
 * Experimental: one tool call a paused turn waits for a person to approve or reject; see [Turn.AwaitingApproval]. Only
 * an agent runtime creates it.
 */
@ExperimentalKaitApi
public class PendingApproval private constructor(
    /** The approval's id, for [ApprovalDecision.approve] and [ApprovalDecision.reject]. */
    public val approvalId: String,
    /** Id of the model's tool call it is for. */
    public val toolCallId: String,
    /** Name of the tool the call runs. */
    public val toolName: String,
    /** The call's arguments, as the person should see them; [binding] holds their hash. */
    public val arguments: JsonObject,
    /** What the approval allows: run, step, tool, arguments hash, principal, tenant and domain version. */
    public val binding: ApprovalBinding,
    /** Instant, on the execution store's time, from which the approval can neither be decided nor used. */
    public val expiresAt: Instant,
    /**
     * Experimental: the reference the execution store issued for this approval, which names it and reveals nothing
     * else, for the person who should decide; null when the store issues none. See [ExecutionStore.approvalReference].
     */
    public val reference: String?,
    /**
     * Experimental: why this call needs a person, with what the turn did so far, as the tool's
     * `requireApproval(because = ...)` says at the moment the approval is read, and that the call would go over a limit over
     * every run (`limitTotal`), where that is so; null when neither applies. It is built from arguments the model wrote, as
     * [arguments] are, so escape it before you show it.
     */
    public val because: String?,
) {
    internal constructor(
        approvalId: String,
        toolCallId: String,
        toolName: String,
        arguments: JsonObject,
        binding: ApprovalBinding,
        expiresAt: Instant,
    ) : this(approvalId, toolCallId, toolName, arguments, binding, expiresAt, null, null)

    /** Returns a copy with [approvalId] replaced. */
    public fun withApprovalId(approvalId: String): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Returns a copy with [toolCallId] replaced. */
    public fun withToolCallId(toolCallId: String): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Returns a copy with [toolName] replaced. */
    public fun withToolName(toolName: String): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Returns a copy with [arguments] replaced. */
    public fun withArguments(arguments: JsonObject): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Returns a copy with [binding] replaced. */
    public fun withBinding(binding: ApprovalBinding): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Returns a copy with [expiresAt] replaced. */
    public fun withExpiresAt(expiresAt: Instant): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Experimental: returns a copy with [reference] replaced. */
    public fun withReference(reference: String?): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    /** Experimental: returns a copy with [because] replaced. */
    public fun withBecause(because: String?): PendingApproval =
        PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because)

    override fun equals(other: Any?): Boolean =
        other is PendingApproval && approvalId == other.approvalId && toolCallId == other.toolCallId &&
            toolName == other.toolName && arguments == other.arguments && binding == other.binding &&
            expiresAt == other.expiresAt && reference == other.reference && because == other.because

    override fun hashCode(): Int = listOf(approvalId, toolCallId, toolName, arguments, binding, expiresAt, reference, because).hashCode()

    override fun toString(): String =
        "PendingApproval(approvalId=$approvalId, toolCallId=$toolCallId, toolName=$toolName, arguments=$arguments, " +
            "binding=$binding, expiresAt=$expiresAt, reference=$reference, because=$because)"
}

/**
 * Experimental: a person's decision on one approval, made with [approve] or [reject] and passed to [Agent.resume],
 * which records it in the execution store. A decision is final: an approval decided once cannot be decided again.
 * Kait does not authenticate anyone: [decidedBy] must come from the application's authenticated context, never from a
 * request body.
 */
@ExperimentalKaitApi
public class ApprovalDecision internal constructor(
    /** The approval decided. */
    public val approvalId: String,
    /** True to approve, false to reject. */
    public val approved: Boolean,
    /** Principal of the person deciding; the tool's approver rule must accept it. */
    public val decidedBy: String,
    /** For a rejection, what the model is told as the call's result, without [decidedBy]; null for an approval. */
    public val message: String?,
    /** For an approval with changed arguments, the arguments the call runs with instead of the model's; null otherwise. */
    public val arguments: JsonObject? = null,
    /** Experimental: what the store keeps with the decision for later readers ([ApprovalRecord.note]); null for none. */
    public val note: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is ApprovalDecision && approvalId == other.approvalId && approved == other.approved &&
            decidedBy == other.decidedBy && message == other.message && arguments == other.arguments && note == other.note

    override fun hashCode(): Int = listOf(approvalId, approved, decidedBy, message, arguments, note).hashCode()

    override fun toString(): String =
        "ApprovalDecision(approvalId=$approvalId, approved=$approved, decidedBy=$decidedBy, message=$message, " +
            "arguments=$arguments, note=$note)"

    /** Experimental: makes the decisions [Agent.resume] records. */
    public companion object {
        /** Experimental: the longest rejection [message] [reject] takes, in characters. */
        @ExperimentalKaitApi
        public const val MAX_MESSAGE_LENGTH: Int = 1000

        /**
         * Experimental: approves [approvalId] as [by], for [Agent.resume]. The approval then allows its one call one
         * start, while it has not expired, and only if the tool's approver rule accepts [by]; the attempts of that
         * start follow the tool's retry policy. A blank id or principal throws IllegalArgumentException.
         */
        @ExperimentalKaitApi
        public fun approve(approvalId: String, by: String): ApprovalDecision {
            requireDecider(approvalId, by)
            return ApprovalDecision(approvalId, approved = true, decidedBy = by, message = null)
        }

        /**
         * Experimental: approves [approvalId] as [by] and keeps [note] with the decision, such as a ticket number or why it
         * is right: [ApprovalRecord.note]. People read it there; the model never does, and no event holds it. A blank id or
         * principal, and a note that is blank, longer than [ApprovalRecord.MAX_NOTE_LENGTH] characters or holds a control
         * character, a line break included, throw IllegalArgumentException.
         */
        @ExperimentalKaitApi
        public fun approve(approvalId: String, by: String, note: String): ApprovalDecision {
            requireDecider(approvalId, by)
            return ApprovalDecision(approvalId, approved = true, decidedBy = by, message = null, note = requireNote(note))
        }

        /**
         * Experimental: approves [approvalId] as [by] with [arguments] in place of the model's, for [Agent.resume]: the
         * call runs with [arguments], under an approval of exactly them, and the model reads with its result that an
         * approver changed them, never who. Only a tool declared with `requireApproval(..., editable = true)` takes it, and [arguments]
         * must decode as the tool's input; otherwise KaitConfigurationException KAIT-E140 and nothing is recorded.
         * Arguments equal to the requested ones are a plain approval. A blank id or principal throws
         * IllegalArgumentException, and [arguments] over 1048576 characters or nested deeper than 64 levels
         * KaitConfigurationException KAIT-E142.
         */
        @ExperimentalKaitApi
        public fun approve(approvalId: String, by: String, arguments: JsonObject): ApprovalDecision {
            requireDecider(approvalId, by)
            argumentsOverLimit(arguments)?.let {
                throw KaitConfigurationException("KAIT-E142", "Approval '$approvalId' was not decided: the decision has $it. Send smaller arguments.")
            }
            return ApprovalDecision(approvalId, approved = true, decidedBy = by, message = null, arguments = arguments)
        }

        /** Experimental: approves with changed [arguments] and keeps [note] with the decision, as the two functions above say. */
        @ExperimentalKaitApi
        public fun approve(approvalId: String, by: String, arguments: JsonObject, note: String): ApprovalDecision {
            val changed = approve(approvalId, by, arguments)
            return ApprovalDecision(approvalId, approved = true, by, message = null, changed.arguments, requireNote(note))
        }

        /**
         * Experimental: rejects [approvalId] as [by], for [Agent.resume]. The call never runs; the model reads, as the
         * call's result, that the approval was denied, followed by [message], never [by], and the turn goes on. A blank
         * id or principal, and a message that is blank, longer than [MAX_MESSAGE_LENGTH] characters or holds a control
         * character, a line break included, throw IllegalArgumentException.
         */
        @ExperimentalKaitApi
        public fun reject(approvalId: String, by: String, message: String): ApprovalDecision {
            requireDecider(approvalId, by)
            require(message.isNotBlank()) {
                "reject needs a message the model can act on, such as \"Too expensive; look for a cheaper hotel.\""
            }
            require(message.length <= MAX_MESSAGE_LENGTH && message.none { it.isISOControl() }) {
                "reject takes a message of at most $MAX_MESSAGE_LENGTH characters on one line, with no control " +
                    "characters, since the model reads it as the call's result; got ${message.length} characters."
            }
            return ApprovalDecision(approvalId, approved = false, decidedBy = by, message = message)
        }

        /**
         * Experimental: rejects [approvalId] with [message], which the model reads, and keeps [note] with the decision, which
         * it does not read, as [approve] with a note does.
         */
        @ExperimentalKaitApi
        public fun reject(approvalId: String, by: String, message: String, note: String): ApprovalDecision {
            val rejected = reject(approvalId, by, message)
            return ApprovalDecision(approvalId, approved = false, by, rejected.message, note = requireNote(note))
        }
    }
}

private fun requireNote(note: String): String = note.also {
    require(note.isNotBlank() && note.length <= ApprovalRecord.MAX_NOTE_LENGTH && note.none { it.isISOControl() }) {
        "The note of a decision is text of 1 to ${ApprovalRecord.MAX_NOTE_LENGTH} characters on one line, with no control " +
            "characters; got ${note.length} characters. Leave it out, or shorten it and keep the rest in your own records."
    }
}

private fun requireDecider(approvalId: String, by: String) {
    require(approvalId.isNotBlank()) { "A decision needs the approval id from Turn.AwaitingApproval.approvals." }
    require(by.isNotBlank()) { "A decision needs the principal of the person deciding, such as their user id." }
}

/**
 * Experimental: who a turn that can pause belongs to: [principal] and [tenant], as the application authenticated them.
 * [Agent.start] keeps it with the run, and [Agent.resume] continues the run only for the same owner. Kait does not
 * authenticate anyone: build it from the application's authenticated context, never from a request body. A blank
 * principal or tenant throws IllegalArgumentException.
 */
@ExperimentalKaitApi
public class TurnOwner(
    /** The authenticated principal the turn runs for, such as a user id. */
    public val principal: String,
    /** The tenant the principal belongs to. */
    public val tenant: String,
) {
    init {
        require(principal.isNotBlank()) { "A turn owner needs the authenticated principal, such as a user id." }
        require(tenant.isNotBlank()) { "A turn owner needs the principal's tenant; use one fixed value for a single tenant." }
    }

    /** Returns a copy with [principal] replaced. */
    public fun withPrincipal(principal: String): TurnOwner = TurnOwner(principal, tenant)

    /** Returns a copy with [tenant] replaced. */
    public fun withTenant(tenant: String): TurnOwner = TurnOwner(principal, tenant)

    override fun equals(other: Any?): Boolean = other is TurnOwner && principal == other.principal && tenant == other.tenant

    override fun hashCode(): Int = listOf(principal, tenant).hashCode()

    override fun toString(): String = "TurnOwner(principal=$principal, tenant=$tenant)"
}

/** KAIT-E219: this agent's runtime does not run turns that can pause, so [what] is not available. */
internal fun turnsNotSupported(what: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E219",
        "This agent's runtime does not support $what, so nothing ran. Build the agent with the built-in runtime " +
            "(createAgent { } from kait-core), or override start, resume, streamTurn and streamResume in its AgentCalls.",
    )
