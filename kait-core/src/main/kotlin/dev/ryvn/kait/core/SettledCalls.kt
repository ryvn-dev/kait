@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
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
 * [kept] says that the call's step holds more of its result than the text, as a later version may write it.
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
) {
    /** Whether the call is one the turn completed: it was not refused, and no middleware answered it before its handler. */
    val ran: Boolean
        get() = outcome != ToolCallOutcome.Rejected && !(answered == AnsweredBy.Middleware && handler == HandlerEnd.NotCalled)

    /** This call, a write whose outcome was unknown, once its step says that it ended with [outcome]. */
    fun endedAs(outcome: ToolCallOutcome): SettledCall =
        SettledCall(at, callId, tool, writes, outcome, handler, StoredEnd.Stored, answered, key, arguments, kept)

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
    private val children = ConcurrentHashMap<CallPosition, ChildCall>()

    /** Keeps [call], in place of what was known of the call at its place before. */
    fun settled(call: SettledCall) {
        settled[call.at] = call
    }

    fun handedOver(call: ChildCall) {
        children[call.at] = call
    }

    /** How the call at [at] ended; null for one that has not ended, or ended in a version that did not keep it. */
    operator fun get(at: CallPosition): SettledCall? = settled[at]

    /** The calls that ended, in the order the model made them. */
    fun settled(): List<SettledCall> = settled.values.sortedWith(compareBy({ it.at.step }, { it.at.index }))

    /** Where the calls are that ended or handed their work over. */
    fun positions(): Set<CallPosition> = settled.keys + children.keys

    fun children(): List<ChildCall> = children.values.sortedWith(compareBy({ it.at.step }, { it.at.index }))
}

/**
 * How [call], the call at [at] to a tool that [writes] or not, ended as its step holds it; null while the step holds no
 * end. The step of a call that was refused has no intent, and so neither a key nor what the call was sent with.
 */
internal fun StoredRun.settledCall(at: CallPosition, call: ToolCall, writes: Boolean): SettledCall? {
    val step = turnStep(at.step, at.index)
    val record = toolRecord(step) ?: return null
    val outcome = when (record) {
        is StepRecord.Started -> return null
        is StepRecord.Completed -> ToolCallOutcome.Completed
        is StepRecord.Failed -> recordedResult(call.id, record.error, completed = false).outcome
    }
    val started = record.intent != null
    val handler = when {
        outcome == ToolCallOutcome.Completed -> HandlerEnd.Returned
        !started -> HandlerEnd.NotCalled
        outcome == ToolCallOutcome.Rejected -> HandlerEnd.Refused
        else -> HandlerEnd.FailedNothingDone
    }
    val sent = approvals.lastOrNull { it.binding.step == step && it.state != ApprovalState.Pending }?.editedArguments ?: call.arguments
    return SettledCall(
        at, call.id, call.name, writes, outcome, handler, StoredEnd.Stored,
        if (handler == HandlerEnd.NotCalled) AnsweredBy.Nobody else AnsweredBy.Handler,
        key = record.intentText("idempotencyKey").takeIf { writes },
        arguments = sent.takeIf { writes && started },
    )
}
