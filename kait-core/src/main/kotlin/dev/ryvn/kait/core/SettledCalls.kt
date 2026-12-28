@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Who gave a call the answer its turn went on with: its handler, a middleware in the handler's place, a person, which no
 * version writes yet, or nobody, for a call that was refused.
 */
internal enum class AnsweredBy { Handler, Middleware, Person, Nobody }

/** Whether a handler that ended so gave its call an end of its own. */
internal val HandlerEnd.answers: Boolean
    get() = this != HandlerEnd.NotCalled && this != HandlerEnd.StartMayStand && this != HandlerEnd.StillRunning

/**
 * How the call [callId] of [tool] at [at] ended, as its turn keeps it from then on. [key] and [arguments] are those a write
 * was sent with, an approver's changes included; its arguments are kept only when its handler was called, or may have been.
 * [kept] says that the call's step holds more of its result than the text. [end] is what the call returned, which only
 * this process has: null when that is not known here.
 */
internal class SettledCall(
    val at: CallPosition,
    val callId: String,
    val tool: String,
    val writes: Boolean,
    val outcome: ToolCallOutcome,
    val handler: HandlerEnd,
    val stored: StoredEnd,
    val answered: AnsweredBy,
    val key: String? = null,
    val arguments: JsonObject? = null,
    val kept: Boolean = false,
    val end: ToolEnd? = null,
) {
    /** Whether the call is one the turn completed: it was not refused, and no middleware answered it before its handler. */
    val ran: Boolean
        get() = outcome != ToolCallOutcome.Rejected && !(answered == AnsweredBy.Middleware && handler == HandlerEnd.NotCalled)

    /**
     * This call of run [runId] for whoever reads the run's calls, with the [childRunId] it handed its work to and what the
     * store holds of its start in [open], for a write left without an end.
     */
    fun told(runId: String, childRunId: String?, open: StepRecord.Started? = null): RunToolCall = RunToolCall(
        runId, turnStep(at.step, at.index), tool, writes, outcome,
        handlerCalled = handler != HandlerEnd.NotCalled && handler != HandlerEnd.StartMayStand,
    ).withToolCallId(callId).withIdempotencyKey(key).withChildRunId(childRunId)
        .withContent(end?.result?.content).withFullLength(end?.full?.length).withFullText(end?.full?.text)
        .withUnknown(
            if (childRunId != null || key == null) {
                null
            } else {
                open?.unknownIn(runId) ?: WriteOutcome.Unknown(key, UnknownWhy.NoCheck, since = null, leaseUntil = null)
            },
        )

    /** This call, a write whose outcome was unknown, once its step says that it ended with [outcome] and returned [end]. */
    fun endedAs(outcome: ToolCallOutcome, end: ToolEnd?): SettledCall =
        SettledCall(at, callId, tool, writes, outcome, handler, StoredEnd.Stored, answered, key, arguments, end?.holdsMore == true, end)

    /** This call with what it returned. */
    fun withEnd(end: ToolEnd?): SettledCall =
        SettledCall(at, callId, tool, writes, outcome, handler, stored, answered, key, arguments, kept, end)

    fun encode(): JsonObject = buildJsonObject {
        put("step", at.step)
        put("index", at.index)
        put("callId", callId)
        put("tool", tool)
        put("writes", writes)
        put("outcome", wordOf(outcome))
        put("handler", wordOf(handler))
        put("stored", wordOf(stored))
        put("answered", wordOf(answered))
        key?.let { put("key", it) }
        arguments?.let { put("arguments", it) }
        if (kept) put("kept", true)
    }

    companion object {
        /** Reads a call [encode] wrote, throwing on a field missing or of the wrong type and on a word this version does not know. */
        fun decode(fields: JsonObject): SettledCall {
            val writes = flagIn(fields, "writes")
            val key = fields["key"]?.let { textIn(fields, "key") }
            val arguments = fields["arguments"]?.jsonObject
            require(writes || (key == null && arguments == null)) { "settled holds the key or arguments of a call that does not write" }
            return SettledCall(
                positionIn(fields), textIn(fields, "callId"), textIn(fields, "tool"), writes,
                wordIn<ToolCallOutcome>(fields, "outcome"), wordIn<HandlerEnd>(fields, "handler"), wordIn<StoredEnd>(fields, "stored"),
                wordIn<AnsweredBy>(fields, "answered"), key, arguments, kept = fields["kept"] != null && flagIn(fields, "kept"),
            )
        }

        /** How a checkpoint writes [value]: its name, beginning in lower case. */
        private fun wordOf(value: Enum<*>): String = value.name.replaceFirstChar(Char::lowercaseChar)

        private inline fun <reified E : Enum<E>> wordIn(fields: JsonObject, key: String): E {
            val word = textIn(fields, key)
            return enumValues<E>().firstOrNull { wordOf(it) == word }
                ?: throw IllegalArgumentException("settled says $key '$word', which this version does not know")
        }
    }
}

/** The child run [runId] that the call at [at] handed its work to. */
internal class ChildCall(val at: CallPosition, val runId: String) {
    fun encode(): JsonObject = buildJsonObject {
        put("step", at.step)
        put("index", at.index)
        put("runId", runId)
    }

    companion object {
        fun decode(fields: JsonObject): ChildCall = ChildCall(
            positionIn(fields), textIn(fields, "runId").also { require(isChildRunId(it)) { "children names run '$it', which is no child run" } },
        )
    }
}

/** A call of [tool] at [at] that its turn ended without starting; [writes] is null when the turn does not say. */
internal class NotStartedCall(val at: CallPosition, val tool: String, val writes: Boolean?) {
    fun encode(): JsonObject = buildJsonObject {
        put("step", at.step)
        put("index", at.index)
        put("tool", tool)
        writes?.let { put("writes", it) }
    }

    companion object {
        fun decode(fields: JsonObject): NotStartedCall =
            NotStartedCall(positionIn(fields), textIn(fields, "tool"), fields["writes"]?.let { flagIn(fields, "writes") })
    }
}

/**
 * The [calls] the model made in model step [step], which its turn has not all answered yet: those [answered] have their
 * result.
 */
internal class OpenReply(val step: Int, val calls: List<ToolCall>, val answered: Set<Int> = emptySet()) {
    /**
     * The calls of this reply of which neither the turn, which knows of those [known], nor a step in [stored] holds
     * anything: they were not started, unless they are reads whose process stopped before the turn was saved again.
     * [writes] says whether call number `it` is to a tool that writes, null when that is not known.
     */
    fun notStarted(stored: StoredRun, known: Set<CallPosition>, writes: (Int) -> Boolean?): List<NotStartedCall> =
        calls.indices.filter { it !in answered && CallPosition(step, it) !in known && stored.toolRecord(turnStep(step, it)) == null }
            .map { NotStartedCall(CallPosition(step, it), calls[it].name, writes(it)) }
}

/**
 * What a run keeps of its tool calls until its turn is saved next: how each one ended, and the child runs it handed work
 * to. Each is added as it happens, so a crash before that save loses none that a resume cannot read back from a step, or
 * run again.
 */
internal class RunCalls {
    private val settled = ConcurrentHashMap<CallPosition, SettledCall>()
    private val noted = ConcurrentHashMap<CallPosition, SettledCall>()
    private val children = ConcurrentHashMap<CallPosition, ChildCall>()

    /**
     * Whether [told] names every call of the run that is over: not until a resumed turn's calls were read back, and never
     * for a turn that made calls before turns kept how they ended.
     */
    @Volatile
    var allKnown: Boolean = false

    /** The steps of the run found without an end when its turn stopped, for what [told] says of their start. */
    @Volatile
    var open: List<StepRecord.Started> = emptyList()

    /** Keeps [call], in place of what was known of the call at its place before. */
    fun settled(call: SettledCall) {
        settled[call.at] = call
    }

    /**
     * Notes for [told] how [call] stands, which the turn itself reads from the call's step or its child run: a turn that
     * goes on keeps its end then, in place of this.
     */
    fun noted(call: SettledCall) {
        noted[call.at] = call
    }

    fun handedOver(call: ChildCall) {
        children[call.at] = call
    }

    /** How the call at [at] ended; null for one that has not ended, or ended in a version that did not keep it. */
    operator fun get(at: CallPosition): SettledCall? = settled[at]

    /** The calls that ended, in the order the model made them. */
    fun settled(): List<SettledCall> = settled.values.sortedWith(compareBy({ it.at.step }, { it.at.index }))

    /** The calls of run [runId] that are over, in the order the model made them, for whoever reads its result or failure. */
    fun told(runId: String): List<RunToolCall> =
        (noted + settled).values.sortedWith(compareBy({ it.at.step }, { it.at.index })).let { told(runId, it, children.values, open) }

    /** Whether a write that ended here has an outcome nobody knows. */
    fun holdUnknown(): Boolean = (noted + settled).values.any { it.outcome == ToolCallOutcome.Unknown }

    /** Whether the model was sent a cut output of one of the calls that ended. */
    fun holdCut(): Boolean = settled.values.any { it.end?.full != null }

    /** Where the calls are that ended or handed their work over. */
    fun positions(): Set<CallPosition> = settled.keys + children.keys

    fun children(): List<ChildCall> = children.values.sortedWith(compareBy({ it.at.step }, { it.at.index }))
}

/**
 * The [calls] of run [runId] for whoever reads them, each with the one of its [children] that it handed its work to and the
 * one of the [open] steps that is its own.
 */
internal fun told(
    runId: String,
    calls: List<SettledCall>,
    children: Collection<ChildCall>,
    open: List<StepRecord.Started> = emptyList(),
): List<RunToolCall> = calls.map { call ->
    call.told(
        runId, children.firstOrNull { it.at == call.at }?.runId,
        open.firstOrNull { it.step == turnStep(call.at.step, call.at.index) },
    )
}

/**
 * The call [call] at [at] of run [parentId] that was handed to a child run, as it ended for its turn or stands: the child's
 * own state keeps the end the call's [handler] came to, and its key is the call's operation id.
 */
internal fun delegatedCall(
    call: ToolCall,
    at: CallPosition,
    parentId: String,
    outcome: ToolCallOutcome,
    handler: HandlerEnd,
    answered: AnsweredBy,
): SettledCall = SettledCall(
    at, call.id, call.name, writes = true, outcome, handler, StoredEnd.Stored, answered,
    operationIdFor(parentId, at.step, at.index), call.arguments,
)

/**
 * How the calls of this step that have no result in the turn stand in [stored], the run it was read from: ended as their
 * steps say, or unknown for a write whose step was started and for work handed to a child agent. [writes] says whether a
 * call is to a tool that writes.
 */
internal fun TurnCheckpoint.Tools.standing(stored: StoredRun, writes: (ToolCall) -> Boolean): List<SettledCall> =
    calls.withIndex().filter { (index, _) -> index !in results }.mapNotNull { (index, call) ->
        val at = CallPosition(progress.step, index)
        val record = stored.startedToolRecord(turnStep(at.step, at.index))
        when {
            link?.index == index ->
                delegatedCall(call, at, stored.run.runId, ToolCallOutcome.Unknown, HandlerEnd.StillRunning, AnsweredBy.Handler)
            record == null -> null
            record is StepRecord.Started -> SettledCall(
                at, call.id, call.name, writes = true, ToolCallOutcome.Unknown, HandlerEnd.OutcomeUnknown, StoredEnd.NothingToStore,
                AnsweredBy.Handler, record.intentText("idempotencyKey"),
            )
            else -> stored.settledCall(at, call, writes(call))
        }
    }

/** How the tool call that this record is of ended; null while it is started. */
internal val StepRecord.toolOutcome: ToolCallOutcome?
    get() = when (this) {
        is StepRecord.Started -> null
        is StepRecord.Completed -> ToolCallOutcome.Completed
        is StepRecord.Failed -> recordedResult("", error, completed = false).outcome
    }

/**
 * How [call], the call at [at] to a tool that [writes] or not, ended as its step holds it; null while the step holds no
 * end. The step of a read, or of a call that was refused, has no intent, and so neither a key nor what the call was sent
 * with.
 */
internal fun StoredRun.settledCall(at: CallPosition, call: ToolCall, writes: Boolean): SettledCall? {
    val step = turnStep(at.step, at.index)
    val record = toolRecord(step) ?: return null
    val outcome = record.toolOutcome ?: return null
    val started = record.intent != null
    val handler = when {
        outcome == ToolCallOutcome.Completed -> HandlerEnd.Returned
        !started && !record.isReadCall -> HandlerEnd.NotCalled
        outcome == ToolCallOutcome.Rejected -> HandlerEnd.Refused
        else -> HandlerEnd.FailedNothingDone
    }
    val sent = approvals.lastOrNull { it.binding.step == step && it.state != ApprovalState.Pending }?.editedArguments ?: call.arguments
    return SettledCall(
        at, call.id, call.name, writes, outcome, handler, StoredEnd.Stored,
        if (handler == HandlerEnd.NotCalled) AnsweredBy.Nobody else AnsweredBy.Handler,
        key = record.intentText("idempotencyKey").takeIf { writes },
        arguments = sent.takeIf { writes && started },
        kept = record.toolEnd(call.id)?.holdsMore == true,
        end = record.toolEnd(call.id),
    )
}

/**
 * The calls this turn kept, each with what it returned as far as that is still there: from its step in [stored] for a call
 * whose step holds more than the text, from [results] for a call of the step the turn stopped in, else from the message
 * that has the call's id, when that is one message and one call.
 */
internal fun TurnProgress.settledWithEnds(stored: StoredRun?, results: Map<Int, ToolResult> = emptyMap()): List<SettledCall> {
    val outputs = messages.filterIsInstance<Message.ToolOutput>().groupBy { it.toolCallId }
    val calls = settled.groupingBy { it.callId }.eachCount()
    fun told(call: SettledCall): ToolEnd? = outputs[call.callId]?.singleOrNull()?.takeIf { calls[call.callId] == 1 }?.let { output ->
        ToolEnd(ToolResult(call.callId, output.text, output.isError).run { withContent(content.withParts(output.parts)) }.withOutcome(call.outcome))
    }
    return settled.map { call ->
        val end = call.end
            ?: stored?.takeIf { call.kept }?.toolRecord(turnStep(call.at.step, call.at.index))?.toolEnd(call.callId)
            ?: results[call.at.index]?.takeIf { call.at.step == step }?.let { ToolEnd(it.withToolCallId(call.callId)) }
            ?: told(call)
        call.withEnd(end)
    }
}
