@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The JSON body of one request to [api], from the settings [openAi] was given. */
internal class OpenAiRequestWriter(
    private val model: String,
    private val api: OpenAiApi,
    private val reasoningEffort: String?,
    private val structuredOutputStrict: Boolean,
    private val extraBody: JsonObject,
    openAiLimits: Boolean,
) {
    private val files = UserMessageFiles(api, openAiLimits)

    /** The body of [request], with the bytes of the files its messages name; KAIT-E212 for a part that cannot be sent. */
    suspend fun requestBody(request: ModelRequest, stream: Boolean): JsonObject {
        val contents = files.read(request.messages)
        return if (api == OpenAiApi.Responses) {
            responsesRequestBody(request, stream, contents)
        } else {
            chatRequestBody(request, stream, contents)
        }
    }

    private fun responsesRequestBody(request: ModelRequest, stream: Boolean, contents: Map<FileContentPart, String?>): JsonObject =
        buildJsonObject {
            request.temperature?.let { put("temperature", it) }
            reasoningEffort?.let {
                putJsonObject("reasoning") { put("effort", it) }
            }
            if (request.tools.isNotEmpty()) put("tool_choice", "auto")
            put("store", false)
            for ((key, value) in extraBody) put(key, value)
            put("model", model)
            put("stream", stream)
            val instructions = request.messages
                .filterIsInstance<Message.System>()
                .joinToString("\n\n") { it.text }
            if (instructions.isNotEmpty()) put("instructions", instructions)
            putJsonArray("input") {
                for (message in request.messages) {
                    when (message) {
                        is Message.System -> Unit
                        is Message.User -> add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", files.content(message, contents))
                            },
                        )
                        is Message.Assistant -> {
                            if (message.text.isNotEmpty() || message.toolCalls.isEmpty()) {
                                add(
                                    buildJsonObject {
                                        put("role", "assistant")
                                        put("content", message.text)
                                    },
                                )
                            }
                            for (call in message.toolCalls) {
                                add(
                                    buildJsonObject {
                                        put("type", "function_call")
                                        put("call_id", call.id)
                                        put("name", call.name)
                                        put("arguments", call.arguments.toString())
                                    },
                                )
                            }
                        }
                        is Message.ToolOutput -> add(
                            buildJsonObject {
                                put("type", "function_call_output")
                                put("call_id", message.toolCallId)
                                put("output", message.text)
                            },
                        )
                    }
                }
            }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in request.tools) {
                        add(
                            buildJsonObject {
                                put("type", "function")
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                                put("strict", false)
                            },
                        )
                    }
                }
            }
            val responseSchema = request.responseSchema
            if (responseSchema != null && isObjectSchema(responseSchema)) {
                putJsonObject("text") {
                    putJsonObject("format") {
                        put("type", "json_schema")
                        put("name", request.responseSchemaName ?: "response")
                        put("strict", structuredOutputStrict)
                        put(
                            "schema",
                            if (structuredOutputStrict) {
                                strictSchema(responseSchema)
                            } else {
                                responseSchema
                            },
                        )
                    }
                }
            }
        }

    private fun chatRequestBody(request: ModelRequest, stream: Boolean, contents: Map<FileContentPart, String?>): JsonObject = buildJsonObject {
        if (stream) {
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        request.temperature?.let { put("temperature", it) }
        reasoningEffort?.let { put("reasoning_effort", it) }
        if (request.tools.isNotEmpty()) put("tool_choice", "auto")
        for ((key, value) in extraBody) put(key, value)
        put("model", model)
        put("stream", stream)
        putJsonArray("messages") {
            for (message in request.messages) add(messageJson(message, contents))
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in request.tools) {
                    add(
                        buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                            }
                        },
                    )
                }
            }
        }
        val responseSchema = request.responseSchema
        if (responseSchema != null && isObjectSchema(responseSchema)) {
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", request.responseSchemaName ?: "response")
                    put("strict", structuredOutputStrict)
                    put(
                        "schema",
                        if (structuredOutputStrict) {
                            strictSchema(responseSchema)
                        } else {
                            responseSchema
                        },
                    )
                }
            }
        }
    }

    private fun messageJson(message: Message, contents: Map<FileContentPart, String?>): JsonObject = when (message) {
        is Message.System -> buildJsonObject {
            put("role", "system")
            put("content", message.text)
        }
        is Message.User -> buildJsonObject {
            put("role", "user")
            put("content", files.content(message, contents))
        }
        is Message.Assistant -> buildJsonObject {
            put("role", "assistant")
            put("content", message.text)
            if (message.toolCalls.isNotEmpty()) {
                putJsonArray("tool_calls") {
                    for (call in message.toolCalls) {
                        add(
                            buildJsonObject {
                                put("id", call.id)
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", call.name)
                                    put("arguments", call.arguments.toString())
                                }
                            },
                        )
                    }
                }
            }
        }
        is Message.ToolOutput -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("content", message.text)
        }
    }
}

private fun isObjectSchema(schema: JsonObject): Boolean =
    schema["type"].stringOrNull() == "object" || schema.containsKey("properties")

// Strict structured-output mode requires every property to be required.
internal fun strictSchema(schema: JsonObject): JsonObject {
    val result = LinkedHashMap<String, JsonElement>()
    for ((key, value) in schema) {
        result[key] = when {
            key == "properties" && value is JsonObject -> JsonObject(
                value.mapValues { (_, propertySchema) ->
                    (propertySchema as? JsonObject)?.let { strictSchema(it) } ?: propertySchema
                },
            )
            key == "items" && value is JsonObject -> strictSchema(value)
            key == "anyOf" && value is JsonArray -> JsonArray(
                value.map { (it as? JsonObject)?.let { obj -> strictSchema(obj) } ?: it },
            )
            else -> value
        }
    }
    val properties = result["properties"] as? JsonObject
    if (properties != null) {
        result["required"] = JsonArray(properties.keys.map { JsonPrimitive(it) })
        result["additionalProperties"] = JsonPrimitive(false)
    }
    return JsonObject(result)
}
