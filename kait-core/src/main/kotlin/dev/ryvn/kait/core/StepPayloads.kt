package dev.ryvn.kait.core

import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The payloads the runtime records for a step and reads back, and the reconcile functions record for the application.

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
