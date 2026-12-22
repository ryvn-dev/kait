package dev.ryvn.kait.core

import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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

/** The [outcome] of a tool call recorded as a step, with the [text] a resumed run reads as the tool's result. */
internal fun toolStepPayload(outcome: ToolCallOutcome, text: String): JsonObject = buildJsonObject {
    put("v", 1)
    put("outcome", outcome.name.lowercase())
    put("text", text)
}
