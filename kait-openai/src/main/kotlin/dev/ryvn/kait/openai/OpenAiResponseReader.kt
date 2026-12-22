package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/** Reads a Chat Completions or Responses reply into a [ModelResponse]; an unreadable one throws through [errors]. */
internal class OpenAiResponseReader(
    private val messageEndpoint: String,
    private val errors: OpenAiErrors,
) {
    fun parseCompletion(bodyText: String): ModelResponse {
        val root = try {
            json.parseToJsonElement(bodyText).objectOrNull()
                ?: throw errors.invalidJson(bodyText)
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw errors.invalidJson(bodyText, e)
        }
        root["error"]?.takeUnless { it is JsonNull }
            ?.let { throw errors.providerError(it) }
        val choice = root["choices"].arrayOrNull()?.firstOrNull().objectOrNull()
            ?: throw ProviderException(
                null,
                "Provider response had no choices (${errors.bodyDescription(bodyText)}). " +
                    "Check the provider status and request, then retry.",
            )
        val message = choice["message"].objectOrNull()
            ?: throw errors.malformedField("a choice without a message object", bodyText)
        val text = contentText(message["content"], "text", bodyText)
        val refusal = message["refusal"].stringOrNull()
            ?: refusalText(message["content"].arrayOrNull(), bodyText)
        val toolCalls = message["tool_calls"].arrayOrNull()?.map { element ->
            val call = element.objectOrNull() ?: throw errors.malformedField("a tool call that is not an object", bodyText)
            val function = call["function"].objectOrNull()
            toolCall(
                id = call["id"].stringOrNull() ?: "",
                name = function?.get("name").stringOrNull() ?: "",
                rawArguments = function?.get("arguments").stringOrNull(),
            )
        } ?: emptyList()
        return ModelResponse(
            message = Message.Assistant(text, toolCalls),
            usage = parseUsage(root["usage"].objectOrNull(), "prompt_tokens", "completion_tokens"),
            finishReason = parseFinishReason(choice["finish_reason"].stringOrNull()),
        )
            .withRefusal(refusal)
    }

    fun parseResponses(bodyText: String): ModelResponse {
        val root = try {
            json.parseToJsonElement(bodyText).objectOrNull()
                ?: throw errors.invalidJson(bodyText)
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw errors.invalidJson(bodyText, e)
        }
        return responsesModelResponse(root, bodyText)
    }

    fun checkResponseFailure(root: JsonObject, bodyText: String) {
        root["error"]?.takeUnless { it is JsonNull }
            ?.let { throw errors.providerError(it) }
        if (root["status"].stringOrNull() == "failed") {
            throw ProviderException(
                null,
                "Provider response failed from $messageEndpoint " +
                    "(${errors.bodyDescription(bodyText)}). " +
                    "Check the provider status and request, then retry.",
            )
        }
    }

    fun responsesFinishReason(status: String?, root: JsonObject?, hasToolCalls: Boolean): FinishReason {
        val incompleteReason = root?.get("incomplete_details").objectOrNull()
            ?.get("reason").stringOrNull()
        return when {
            status == "incomplete" && incompleteReason == "max_output_tokens" -> FinishReason.Length
            status == "incomplete" && incompleteReason == "content_filter" -> FinishReason.ContentFilter
            status == "incomplete" -> FinishReason.Unknown
            hasToolCalls -> FinishReason.ToolCalls
            else -> FinishReason.Stop
        }
    }

    fun responsesModelResponse(root: JsonObject, bodyText: String): ModelResponse {
        checkResponseFailure(root, bodyText)
        val status = root["status"].stringOrNull()
        val output = root["output"].arrayOrNull() ?: throw errors.noOutput(bodyText)
        val text = StringBuilder()
        val refusal = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        for (element in output) {
            val item = element.objectOrNull() ?: throw errors.malformedField("an output item that is not an object", bodyText)
            when (item["type"].stringOrNull()) {
                "message" -> {
                    text.append(contentText(item["content"], "output_text", bodyText))
                    refusalText(item["content"].arrayOrNull(), bodyText)?.let { refusal.append(it) }
                }
                "function_call" -> toolCalls += toolCall(
                    id = item["call_id"].stringOrNull()
                        ?: item["id"].stringOrNull() ?: "",
                    name = item["name"].stringOrNull() ?: "",
                    rawArguments = item["arguments"].stringOrNull(),
                )
            }
        }
        if (text.isEmpty()) {
            root["output_text"].textOrNull()?.let { text.append(it) }
        }
        return ModelResponse(
            message = Message.Assistant(text.toString(), toolCalls),
            usage = parseUsage(root["usage"].objectOrNull(), "input_tokens", "output_tokens"),
            finishReason = responsesFinishReason(status, root, toolCalls.isNotEmpty()),
        )
            .withRefusal(refusal.toString().takeIf { it.isNotEmpty() })
    }

    // Text content is a string or a list of parts; parts of other types are skipped, anything else is malformed.
    fun contentText(content: JsonElement?, textPartType: String, body: String): String = when (content) {
        null, is JsonNull -> ""
        is JsonArray -> buildString {
            for (element in content) {
                val part = element.objectOrNull() ?: throw errors.malformedContent(body)
                if (part["type"].stringOrNull() == textPartType) {
                    append(part["text"].textOrNull() ?: throw errors.malformedContent(body))
                }
            }
        }
        else -> content.textOrNull() ?: throw errors.malformedContent(body)
    }

    // Refusal parts in order; one without string refusal text is malformed. Null when there are none.
    private fun refusalText(parts: JsonArray?, body: String): String? {
        val refusals = parts.orEmpty()
            .mapNotNull { it.objectOrNull() }
            .filter { it["type"].stringOrNull() == "refusal" }
            .map { it["refusal"].textOrNull() ?: throw errors.malformedField("a refusal part without string refusal", body) }
        return if (refusals.isEmpty()) null else refusals.joinToString("")
    }

    fun toolCall(id: String, name: String, rawArguments: String?): ToolCall {
        if (rawArguments.isNullOrBlank()) {
            return ToolCall(
                id,
                name,
                buildJsonObject { },
                argumentsError = "provider sent missing or blank JSON arguments " +
                    "for tool '$name'",
            )
        }
        argumentsOverLimit(rawArguments)?.let { return ToolCall(id, name, buildJsonObject { }, argumentsError = it) }
        val parsed = runCatching { json.parseToJsonElement(rawArguments) }.getOrNull()
        val arguments = parsed as? JsonObject
        return if (arguments != null) {
            ToolCall(id, name, arguments)
        } else {
            ToolCall(
                id,
                name,
                buildJsonObject { },
                argumentsError = "provider sent malformed or non-object JSON " +
                    "arguments (length ${rawArguments.length} chars)",
            )
        }
    }

    // Usage missing either count, or with one that is not a non-negative integer, is unknown: budgets then estimate.
    fun parseUsage(usage: JsonObject?, inputKey: String, outputKey: String): Usage? {
        if (usage == null) return null
        val input = usage[inputKey].integralOrNull() ?: return null
        val output = usage[outputKey].integralOrNull() ?: return null
        return Usage(input, output)
    }

    fun parseFinishReason(raw: String?): FinishReason = when (raw) {
        "stop" -> FinishReason.Stop
        "tool_calls", "function_call" -> FinishReason.ToolCalls
        "length" -> FinishReason.Length
        "content_filter" -> FinishReason.ContentFilter
        else -> FinishReason.Unknown
    }
}
