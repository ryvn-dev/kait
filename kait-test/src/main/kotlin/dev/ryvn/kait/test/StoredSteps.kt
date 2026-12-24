@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * What a stored step says of itself, read in one place for every check of this module: the search of `verifyWrites`,
 * the search of `searchMoves` and the store that plays faults all ask [storedStep] and read no field themselves.
 *
 * The forms are the ones the runtime writes (docs/stores.md, "Steps" and "The approval lease"). A step in any other form is
 * [NotRead], with a sentence that says why, and is never taken for a write.
 */
internal sealed interface StoredStep {
    /**
     * The end of the step's lease, which a store reads from the intent of any started step (docs/stores.md, "The
     * approval lease"), so it is read for any form too; null when the intent has none.
     */
    val leaseUntil: Instant?

    /**
     * A write tool's call: one of a turn, or with [approvalId] one that ran after an approval. [key] is the idempotency
     * key the handler was given, and [argumentsHash] the hash of the canonical form of the arguments it ran with.
     */
    data class ToolWrite(
        val tool: String,
        val argumentsHash: String?,
        val key: String?,
        val approvalId: String?,
        override val leaseUntil: Instant?,
    ) : StoredStep

    /** A `durableStep` named [step], bound to [boundTo]. */
    data class DurableStep(val step: String, val version: Int?, val boundTo: String, override val leaseUntil: Instant?) : StoredStep

    /** A `turnStep` named [step], bound to [boundTo], whose turn is the run [turn]. */
    data class TurnStep(val step: String, val version: Int?, val boundTo: String, val turn: String, override val leaseUntil: Instant?) : StoredStep

    /** A `readStep`, which has no start: it is known by the mark in its end, and it wrote nothing. */
    data class ReadStep(val version: Int?, val boundTo: String?) : StoredStep {
        override val leaseUntil: Instant? get() = null
    }

    /** The kept answer of a tool call that has no start, one that only read or one refused before it ran: no write. */
    data class ToolAnswer(val tool: String?, val outcome: String) : StoredStep {
        override val leaseUntil: Instant? get() = null
    }

    /** A step in none of the forms above. [why] is a whole sentence for a report. */
    data class NotRead(val why: String, override val leaseUntil: Instant?) : StoredStep
}

/** [storedStep] of a record as a store returns it. */
internal fun storedStep(record: StepRecord): StoredStep =
    storedStep(
        record.step,
        record.intent,
        when (record) {
            is StepRecord.Started -> null
            is StepRecord.Completed -> record.result
            is StepRecord.Failed -> record.error
        },
    )

/**
 * What the step [step] is, by the [intent] it started with, or for one that has none by its [end].
 *
 * A form is told by the fields the runtime gives it and by nothing else: `tool` for a write tool's call, `step` and
 * `boundTo` for a durable step, with `turn` for a turn step, and in an end the mark of a read step or the answer of a
 * tool call. A tool call's form carries its version in `v`; one this module does not know is refused with the others.
 */
internal fun storedStep(step: StepKey, intent: JsonElement?, end: JsonElement? = null): StoredStep {
    if (intent == null) return storedEnd(step, end)
    val fields = intent as? JsonObject ?: return notRead(step, "its intent is no JSON object", null)
    val lease = fields.text("leaseUntil")?.let {
        try {
            Instant.parse(it)
        } catch (other: DateTimeParseException) {
            null
        }
    }
    val tool = fields.text("tool")
    val name = fields.text("step")
    val bound = fields.text("boundTo")
    return when {
        tool != null ->
            if (fields.int("v") == FORM) {
                StoredStep.ToolWrite(tool, fields.text("argumentsHash"), fields.text("idempotencyKey"), fields.text("approvalId"), lease)
            } else {
                notRead(step, "its intent names the tool \"$tool\" in version ${fields["v"] ?: "none"} of the form, and this check reads version $FORM", lease)
            }
        name == null || bound == null -> notRead(step, "its intent has the fields ${fields.keys.sorted()}, which name neither a tool nor a step with what it is bound to", lease)
        else -> fields.text("turn")?.let { StoredStep.TurnStep(name, fields.int("version"), bound, it, lease) } ?: StoredStep.DurableStep(name, fields.int("version"), bound, lease)
    }
}

private fun storedEnd(step: StepKey, end: JsonElement?): StoredStep {
    val fields = end as? JsonObject ?: return notRead(step, "it has no intent and its end is no JSON object", null)
    val outcome = fields.text("outcome")
    return when {
        fields.int("v") != FORM -> notRead(step, "it has no intent and its end is in version ${fields["v"] ?: "none"} of the form, and this check reads version $FORM", null)
        fields.text("kind") == READ -> StoredStep.ReadStep(fields.int("version"), fields.text("boundTo"))
        outcome != null && fields.text("text") != null -> StoredStep.ToolAnswer(fields.text("tool"), outcome)
        else -> notRead(step, "it has no intent and its end has the fields ${fields.keys.sorted()}, which are neither a read step's nor a tool call's answer", null)
    }
}

private fun notRead(step: StepKey, why: String, lease: Instant?): StoredStep.NotRead =
    StoredStep.NotRead(
        "The step \"${step.id}\" (version ${step.version}) is not read as a write: $why. The application or another version of Kait stored it.",
        lease,
    )

private fun JsonObject.text(field: String): String? = (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(field: String): Int? = (this[field] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private const val FORM = 1
private const val READ = "read"
