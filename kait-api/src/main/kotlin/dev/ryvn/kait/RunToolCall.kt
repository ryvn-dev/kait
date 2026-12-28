package dev.ryvn.kait

/**
 * Experimental: one tool call the model asked for in a run that is over for its run, and how it ended.
 * [AgentResult.toolCalls] and [KaitException.toolCalls] list them, and `StoredRun.toolWrites()` of kait-core reads those
 * that have a step from a stored run. [content] is what its tool returned; the arguments are in [AgentResult.messages].
 *
 * What it says of a write, a call with [writes] true:
 * - [outcome] [ToolCallOutcome.Completed] and [handlerCalled]: its handler returned, so it took effect as far as the
 *   handler knows.
 * - [ToolCallOutcome.Unknown]: it may have taken effect. Ask the system it writes to, by [idempotencyKey], before
 *   anything is sent again.
 * - Anything else: the handler said that nothing took effect, or it was not called.
 *
 * A plain class: changed copies come from the `with` functions.
 */
@ExperimentalKaitApi
public class RunToolCall private constructor(
    /** Id of the run the call was made in. */
    public val runId: String,
    /**
     * Where in the run the call was made: the key of its step in an execution store, `tool-call:<model step>:<index>`
     * version 0 for a call of the model's reply, also when no store or step holds it. `reconcileCompleted` and
     * `reconcileFailed` take it.
     */
    public val step: StepKey,
    /** Name of the tool as the model asked for it; an agent need not have such a tool. */
    public val toolName: String,
    /** Whether the tool writes; true for a call handed to a child agent, and false for a tool the agent does not have. */
    public val writes: Boolean,
    /** How the call ended; [ToolCallOutcome.Unknown] for a write that was started and whose end is not known. */
    public val outcome: ToolCallOutcome,
    /**
     * Whether the tool's handler was called. False with [ToolCallOutcome.Completed] says that a `wrapToolCall`
     * middleware answered in its place, so nothing was written.
     */
    public val handlerCalled: Boolean,
    /** Id the model gave the call; null where it is not recorded, as in a step. The ids of two model replies may be equal. */
    public val toolCallId: String?,
    /**
     * Key the write was sent with, or was about to be; null for a read and for a write refused before it had one. A call
     * handed to a child agent has the id of the operation here, which no tool of the child sees.
     */
    public val idempotencyKey: String?,
    /** Id of the child run a call to a child agent handed its work to; null for any other call. That run has its own calls. */
    public val childRunId: String?,
    /**
     * What the call returned, with the text as the model read it, the output limit's cut included, and the artifacts only
     * the application gets. Null for a call that has not ended, and for one that ended before the run was paused or taken
     * over when nothing but a message that is gone, or not told apart by its [toolCallId], held it. A call handed to a
     * child agent has the child's answer as text.
     */
    public val content: ToolContent?,
    /** Characters the tool returned when the output limit cut its text for the model; null for a text the model got whole. */
    public val fullLength: Int?,
    /**
     * The text of a call the output limit cut, its first 1,048,576 characters, while the process that ran it holds it.
     * Null after a pause or a restart: `ExecutionStore.stepOutput` reads it then, by [runId] and [step].
     */
    public val fullText: String?,
    /**
     * Why it is not known whether this write took effect, since when, and the key to ask the other system by, as
     * `recordedWrite` returns it for a write of its own. Null unless [outcome] is [ToolCallOutcome.Unknown], and for a call
     * handed to a child agent: the child's own writes, in run [childRunId], say it.
     */
    public val unknown: WriteOutcome.Unknown?,
) {
    /** A call without the id the model gave it, an idempotency key, a child run or content; set them with the `with` functions. */
    public constructor(
        runId: String,
        step: StepKey,
        toolName: String,
        writes: Boolean,
        outcome: ToolCallOutcome,
        handlerCalled: Boolean,
    ) : this(
        runId, step, toolName, writes, outcome, handlerCalled, toolCallId = null, idempotencyKey = null, childRunId = null,
        content = null, fullLength = null, fullText = null, unknown = null,
    )

    private fun with(
        runId: String = this.runId,
        step: StepKey = this.step,
        toolName: String = this.toolName,
        writes: Boolean = this.writes,
        outcome: ToolCallOutcome = this.outcome,
        handlerCalled: Boolean = this.handlerCalled,
        toolCallId: String? = this.toolCallId,
        idempotencyKey: String? = this.idempotencyKey,
        childRunId: String? = this.childRunId,
        content: ToolContent? = this.content,
        fullLength: Int? = this.fullLength,
        fullText: String? = this.fullText,
        unknown: WriteOutcome.Unknown? = this.unknown,
    ): RunToolCall = RunToolCall(
        runId, step, toolName, writes, outcome, handlerCalled, toolCallId, idempotencyKey, childRunId, content, fullLength, fullText,
        unknown.takeIf { outcome == ToolCallOutcome.Unknown },
    )

    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): RunToolCall = with(runId = runId)

    /** Returns a copy with [step] replaced. */
    public fun withStep(step: StepKey): RunToolCall = with(step = step)

    /** Returns a copy with [toolName] replaced. */
    public fun withToolName(toolName: String): RunToolCall = with(toolName = toolName)

    /** Returns a copy with [writes] replaced. */
    public fun withWrites(writes: Boolean): RunToolCall = with(writes = writes)

    /** Returns a copy with [outcome] replaced. */
    public fun withOutcome(outcome: ToolCallOutcome): RunToolCall = with(outcome = outcome)

    /** Returns a copy with [handlerCalled] replaced. */
    public fun withHandlerCalled(handlerCalled: Boolean): RunToolCall = with(handlerCalled = handlerCalled)

    /** Returns a copy with [toolCallId] replaced. */
    public fun withToolCallId(toolCallId: String?): RunToolCall = with(toolCallId = toolCallId)

    /** Returns a copy with [idempotencyKey] replaced. */
    public fun withIdempotencyKey(idempotencyKey: String?): RunToolCall = with(idempotencyKey = idempotencyKey)

    /** Returns a copy with [childRunId] replaced. */
    public fun withChildRunId(childRunId: String?): RunToolCall = with(childRunId = childRunId)

    /** Returns a copy with [content] replaced. */
    public fun withContent(content: ToolContent?): RunToolCall = with(content = content)

    /** Returns a copy with [fullLength] replaced. */
    public fun withFullLength(fullLength: Int?): RunToolCall = with(fullLength = fullLength)

    /** Returns a copy with [fullText] replaced. */
    public fun withFullText(fullText: String?): RunToolCall = with(fullText = fullText)

    /** Returns a copy with [unknown] replaced; it is null while [outcome] is not [ToolCallOutcome.Unknown]. */
    public fun withUnknown(unknown: WriteOutcome.Unknown?): RunToolCall = with(unknown = unknown)

    override fun equals(other: Any?): Boolean =
        other is RunToolCall &&
            runId == other.runId &&
            step == other.step &&
            toolName == other.toolName &&
            writes == other.writes &&
            outcome == other.outcome &&
            handlerCalled == other.handlerCalled &&
            toolCallId == other.toolCallId &&
            idempotencyKey == other.idempotencyKey &&
            childRunId == other.childRunId &&
            content == other.content &&
            fullLength == other.fullLength &&
            fullText == other.fullText &&
            unknown == other.unknown

    override fun hashCode(): Int =
        listOf(
            runId, step, toolName, writes, outcome, handlerCalled, toolCallId, idempotencyKey, childRunId, content, fullLength, fullText,
            unknown,
        ).hashCode()

    override fun toString(): String =
        "RunToolCall(runId=$runId, step=$step, toolName=$toolName, writes=$writes, outcome=$outcome, " +
            "handlerCalled=$handlerCalled, toolCallId=$toolCallId, idempotencyKey=$idempotencyKey, childRunId=$childRunId, " +
            "content=$content, fullLength=$fullLength, fullText=$fullText, unknown=$unknown)"
}

/**
 * Whether these calls hold at least one write and every write in them went through: for each tool and idempotency key
 * its last call completed and called its handler. A write without a key was refused before it had one, and a write
 * handed to a child agent does not say how the child's own writes ended, so either makes it false.
 */
@ExperimentalKaitApi
internal fun List<RunToolCall>.everyWriteCompleted(): Boolean {
    val writes = filter { it.writes }
    if (writes.isEmpty() || writes.any { it.idempotencyKey == null || it.childRunId != null }) return false
    return writes.associateBy { it.toolName to it.idempotencyKey }.values.all { it.outcome == ToolCallOutcome.Completed && it.handlerCalled }
}
