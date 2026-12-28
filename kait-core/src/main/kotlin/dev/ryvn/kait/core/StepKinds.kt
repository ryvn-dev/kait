@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// Which of the runtime's calls wrote a step's record, and the only ways the runtime reads one: a step id and version name
// one piece of work, so a record of another kind is refused, never read as this call's result.

/** What a step's record is of; [words] names it in an error. */
internal enum class StepKind(val words: String) {
    /** `readStep`, which records no start: the mark is in the payload of its end. */
    Read("a read step"),

    /** `durableStep`, whose intent names the step and its `boundTo`. */
    Durable("a durable step"),

    /** A write of a turn or a call after approval, whose intent names the tool, or a read of a turn, which has none. */
    Tool("a tool call"),

    /** `turnStep`, whose intent names the run that holds the turn. */
    Turn("a turn step"),
}

/** Which of the runtime's calls started a step with [intent]; null for one the application wrote. */
internal fun kindOfIntent(intent: JsonElement): StepKind? {
    val fields = intent as? JsonObject
    return when {
        fields.textField("tool") != null -> StepKind.Tool
        fields.textField("step") == null || fields.textField("boundTo") == null -> null
        fields.textField("turn") != null -> StepKind.Turn
        else -> StepKind.Durable
    }
}

/**
 * The kind of this record: by its intent, or for one that ended without a start by its end, a read step's mark or the
 * answer of a tool call that was refused before it ran. Null for one the application wrote in a form of its own.
 */
internal val StepRecord.kind: StepKind?
    get() = intent?.let { return kindOfIntent(it) } ?: kindOfEnd(end as? JsonObject)

/**
 * Whether this is the step of a tool call that only read. It has no start, and it is kept where the call's message alone
 * would lose some of what the tool returned.
 */
internal val StepRecord.isReadCall: Boolean get() = intent == null && isReadCallEnd(end)

/** What this step ended with, its result or its error; null while it is started. */
internal val StepRecord.end: JsonElement?
    get() = when (this) {
        is StepRecord.Started -> null
        is StepRecord.Completed -> result
        is StepRecord.Failed -> error
    }

private fun kindOfEnd(fields: JsonObject?): StepKind? = when {
    isReadStepEnd(fields) -> StepKind.Read
    fields.numberField("v") != 1 -> null
    fields.textField("outcome") != null && fields.textField("text") != null -> StepKind.Tool
    else -> null
}

/** The string field [key]; null when it is missing or no string. */
internal fun JsonObject?.textField(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject?.numberField(key: String): Int? = (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

/** The record of [step] for `durableStep`; KAIT-E133 when a read step or a tool call wrote it. */
internal fun StoredRun.durableRecord(step: StepKey): StepRecord? = recordFor(step, StepKind.Durable)

/** The record of [step] for `turnStep`; KAIT-E133 when anything else wrote it. */
internal fun StoredRun.turnRecord(step: StepKey): StepRecord? =
    recordFor(step, StepKind.Turn)?.also { if (it.kind == null) throw otherKind(it, StepKind.Turn) }

/** The run that holds the turn of this record, a turn step's; null for a record of another kind. */
internal val StepRecord.turnRunId: String? get() = (intent as? JsonObject).textField("turn")

/** The record of [step] for a tool call; KAIT-E133 when a read step or a durable step wrote it. */
internal fun StoredRun.toolRecord(step: StepKey): StepRecord? = recordFor(step, StepKind.Tool)

/** The record of [step] for `readStep`; KAIT-E133 when anything else wrote it. */
internal fun StoredRun.readRecord(step: StepKey): StepRecord? =
    recordFor(step, StepKind.Read)?.also { if (it.kind == null) throw otherKind(it, StepKind.Read) }

/** The record of [step] for a reconciler, who ends whatever has a start; KAIT-E133 when a read step wrote it. */
internal fun StoredRun.reconcilableRecord(step: StepKey): StepRecord? =
    recordFor(step, StepKind.Durable, StepKind.Tool, StepKind.Turn)

/** The record of [step] when it is of a tool call, else null: for a reader that has nothing to say of other records. */
internal fun StoredRun.startedToolRecord(step: StepKey): StepRecord? = stepRecord(step)?.takeIf { it.kind == StepKind.Tool }

/** Who settled [step], whatever its kind, or null: for a reader that shows it and does nothing by it. */
internal fun StoredRun.settlerOf(step: StepKey): SettledBy? = stepRecord(step)?.settledBy

/** Whether [step] has a record of any kind, so that no other work can start under it. */
internal fun StoredRun.hasRecord(step: StepKey): Boolean = stepRecord(step) != null

/** Whether [step] was started, whatever became of it since; a read step's record has no start. */
internal fun StoredRun.wasStarted(step: StepKey): Boolean = stepRecord(step).let { it != null && it.kind != StepKind.Read }

/** The record of [step], refused when it is of a kind other than [wanted]; one of no known kind is the reader's to judge. */
private fun StoredRun.recordFor(step: StepKey, vararg wanted: StepKind): StepRecord? {
    val record = stepRecord(step) ?: return null
    val kind = record.kind
    if (kind != null && kind !in wanted) throw otherKind(record, wanted.first())
    return record
}

private fun StoredRun.otherKind(record: StepRecord, wanted: StepKind): KaitConfigurationException {
    val step = record.step
    val open = if (record is StepRecord.Started && record.kind != StepKind.Turn) {
        "That step was started and its outcome is not recorded, so its call may already have happened: first ask the " +
            "other system by your idempotency key and record what it says with reconcileCompleted or reconcileFailed. "
    } else {
        ""
    }
    return KaitConfigurationException(
        "KAIT-E133",
        "Step '${step.id}' version ${step.version} of run '${run.runId}' is recorded as " +
            "${record.kind?.words ?: "a step in another form"}, and this call reads it as ${wanted.words}, so nothing ran " +
            "and no recorded result was returned. ${open}A step id and version are one piece of work of one kind: give " +
            "each its own step id, or use a new version.",
    )
}
