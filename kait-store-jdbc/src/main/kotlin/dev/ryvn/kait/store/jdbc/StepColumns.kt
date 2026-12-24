@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a store keeps beside a step's payload, so that a step is found, and its end read, without the payload: the tool
 * and the idempotency key of the call, and how it ended. Null is "not recorded", and a null [outcome] is "no end".
 */
internal data class StepColumns(val tool: String?, val idempotencyKey: String?, val outcome: String?)

/**
 * The columns of [record], from the fields the runtime writes: `tool` and `idempotencyKey` of the intent, or `tool` of
 * a tool call's end that has no start. A completed step is `completed`; a failed one is what its end says it is when
 * that is `rejected` or `cancelled`, and `failed` otherwise, so that an application's own payload never makes up another word.
 */
internal fun stepColumns(record: StepRecord): StepColumns {
    val end = when (record) {
        is StepRecord.Started -> null
        is StepRecord.Completed -> record.result
        is StepRecord.Failed -> record.error
    }
    val outcome = when (record) {
        is StepRecord.Started -> null
        is StepRecord.Completed -> "completed"
        is StepRecord.Failed -> columnText(end.takeIf(::isVersion1), "outcome")?.takeIf { it in saidByTheEnd } ?: "failed"
    }
    val unstartedCall = record.intent == null && isCallEnd(end)
    return StepColumns(
        tool = columnText(if (unstartedCall) end else record.intent, "tool"),
        idempotencyKey = columnText(record.intent, "idempotencyKey"),
        outcome = outcome,
    )
}

private val saidByTheEnd = setOf("rejected", "cancelled")

/** The end of a tool call as a store keeps it: [payload] without the whole text of a cut output, and that text as [output]. */
internal class KeptEnd(val payload: JsonElement, val output: String?)

/**
 * [end] as a store keeps it. The text in its field `full` goes apart, so that reading a run does not bring it; its
 * length and hash stay, so that the same end recorded again is known by them. Any other payload is kept as it is, and
 * so is a text with a NUL.
 */
internal fun keptEnd(end: JsonElement): KeptEnd {
    val full = (end as? JsonObject)?.takeIf(::isCallEnd)?.get("full") as? JsonObject
    val output = columnText(full, "text")
    if (full == null || output == null || columnText(full, "sha256") == null || "length" !in full) return KeptEnd(end, null)
    return KeptEnd(JsonObject(end + ("full" to JsonObject(full - "text"))), output)
}

/** The text left in the field `full` of the end of [record], or null. */
internal fun textInEnd(record: StepRecord): String? {
    val end = when (record) {
        is StepRecord.Started -> null
        is StepRecord.Completed -> record.result
        is StepRecord.Failed -> record.error
    }
    val text = ((end as? JsonObject)?.takeIf(::isVersion1)?.get("full") as? JsonObject)?.get("text")
    return (text as? JsonPrimitive)?.takeIf { it.isString }?.content
}

private fun isCallEnd(end: JsonElement?): Boolean = isVersion1(end) && columnText(end, "outcome") != null && columnText(end, "text") != null

private fun isVersion1(end: JsonElement?): Boolean = (end as? JsonObject)?.get("v") == JsonPrimitive(1)

/** The text field [key] of [payload]; null for anything else, and for text with a NUL, which PostgreSQL has no column for. */
private fun columnText(payload: JsonElement?, key: String): String? =
    ((payload as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeUnless { '\u0000' in it }
