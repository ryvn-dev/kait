@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ReadStepFailure
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The payloads the runtime records for a step and reads back, and the reconcile functions record for the application.

/**
 * [result] as JSON, encoded by [serializer]. A result that is a [JsonElement] keeps each number as it was written, 19.90
 * as 19.90, because an approval is bound to the spelling of its arguments and a later call may be made from this result.
 * JSON inside a result of another type is written by that type's serializer.
 */
internal fun <T> encodedResult(serializer: KSerializer<T>, result: T): JsonElement {
    // numbersAsWritten returns the same kind of JSON element it is given.
    @Suppress("UNCHECKED_CAST")
    val written = if (result is JsonElement) numbersAsWritten(result) as T else result
    return Json.encodeToJsonElement(serializer, written)
}

@OptIn(ExperimentalSerializationApi::class)
private fun numbersAsWritten(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { numbersAsWritten(it.value) })
    is JsonArray -> JsonArray(element.map(::numbersAsWritten))
    is JsonPrimitive -> if (!element.isString && jsonNumber.matches(element.content)) JsonUnquotedLiteral(element.content) else element
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/** The result of a durable step, [encoded] by the step's serializer. */
internal fun durableResultPayload(encoded: JsonElement): JsonObject = buildJsonObject {
    put("v", 1)
    put("result", encoded)
}

/** The failure of a durable step: its [type], its KAIT-E [code] if it has one, and the [message] a later call throws. */
internal fun durableFailurePayload(type: String, code: String?, message: String?): JsonObject = buildJsonObject {
    put("v", 1)
    put("type", type)
    if (code != null) put("code", code)
    put("message", message)
}

/** The result of read step [step] bound to [bound], [encoded] by the step's serializer. */
internal fun readResultPayload(step: StepKey, bound: String, encoded: JsonElement): JsonObject = buildJsonObject {
    readStepMark(step, bound)
    put("result", encoded)
}

/**
 * The failure [error] of read step [step] bound to [bound], final for [end] after [attempts] runs of its block. Only a
 * failure that says it is final keeps its message: any other may quote what the block read, and keeps its class and code.
 */
internal fun readFailurePayload(step: StepKey, bound: String, end: ReadStepFailure, error: Throwable, attempts: Int?): JsonObject =
    buildJsonObject {
        readStepMark(step, bound)
        put("end", end.name)
        put("type", error::class.qualifiedName ?: "Throwable")
        (error as? KaitException)?.let { put("code", it.code) }
        if (end != ReadStepFailure.RetriesUsedUp) put("message", error.message)
        if (attempts != null) put("attempts", attempts)
    }

/** What tells a read step's end from any other record, there being no intent: its kind, its version and its input. */
private fun JsonObjectBuilder.readStepMark(step: StepKey, bound: String) {
    put("v", 1)
    put("kind", READ_KIND)
    put("version", step.version)
    put("boundTo", bound)
}

/** The [outcome] of a tool call recorded as a step, with the [text] a resumed run reads as the tool's result. */
internal fun toolStepPayload(outcome: ToolCallOutcome, text: String): JsonObject = buildJsonObject {
    put("v", 1)
    put("outcome", outcome.name.lowercase())
    put("text", text)
}

/** The end of a call of [tool] refused with [text] before its write started, so that no intent names the tool. */
internal fun refusedStepPayload(tool: String, text: String): JsonObject =
    JsonObject(toolStepPayload(ToolCallOutcome.Rejected, text) + ("tool" to JsonPrimitive(tool)))
