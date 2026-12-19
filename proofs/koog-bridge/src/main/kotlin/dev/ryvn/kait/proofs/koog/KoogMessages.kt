@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import dev.ryvn.kait.ContentPart
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.TextContentPart
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.Usage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import ai.koog.prompt.message.Message as KoogMessage

/** Kait messages to Koog prompt messages and a Koog assistant reply back to a Kait response. */
internal object KoogMessages {
    /** Content part type under which Koog response parts Kait has no type for (reasoning, attachments) travel. */
    const val KOOG_PART: String = "koog.part"

    private val json = Json

    fun toKoog(messages: List<Message>): List<KoogMessage> {
        val toolNames = mutableMapOf<String, String>()
        return messages.map { message ->
            when (message) {
                is Message.System -> KoogMessage.System(message.text, RequestMetaInfo.Empty)
                is Message.User -> KoogMessage.User(
                    listOf(MessagePart.Text(message.text)).filter { it.text.isNotEmpty() || message.parts.isEmpty() } +
                        message.parts.map(::requestPart),
                    RequestMetaInfo.Empty,
                )
                is Message.Assistant -> {
                    message.toolCalls.forEach { toolNames[it.id] = it.name }
                    val text = listOf(MessagePart.Text(message.text))
                        .filter { it.text.isNotEmpty() || (message.toolCalls.isEmpty() && message.parts.isEmpty()) }
                    KoogMessage.Assistant(
                        text + message.parts.map(::responsePart) +
                            message.toolCalls.map { MessagePart.Tool.Call(it.id, it.name, it.arguments) },
                        ResponseMetaInfo.Empty,
                    )
                }
                is Message.ToolResult -> {
                    val name = toolNames[message.toolCallId] ?: throw IllegalArgumentException(
                        "Tool result '${message.toolCallId}' answers no tool call in an earlier assistant message, " +
                            "and Koog needs the tool name. Send the assistant message with that tool call before its result.",
                    )
                    KoogMessage.User(
                        MessagePart.Tool.Result(message.toolCallId, name, message.text, message.isError),
                        RequestMetaInfo.Empty,
                    )
                }
            }
        }
    }

    fun fromKoog(reply: KoogMessage.Assistant): ModelResponse {
        val calls = reply.parts.filterIsInstance<MessagePart.Tool.Call>()
        val message = Message.Assistant(
            text = reply.textContent(),
            toolCalls = calls.mapIndexed(::toolCall),
            parts = reply.parts.filterNot { it is MessagePart.Text || it is MessagePart.Tool.Call }.map(::opaque),
        )
        return ModelResponse(message, usageOf(reply.metaInfo), finishReasonOf(reply.finishReason))
    }

    fun providerFailure(error: Exception): KaitException {
        val status = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<KoogHttpClientException>()
            .firstNotNullOfOrNull { it.statusCode }
        val summary = error.message?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ")
            ?: error::class.simpleName
        val message = "Koog prompt executor failed${status?.let { " with HTTP $it" } ?: ""}: $summary. " +
            "Check the Koog client's model, key and endpoint; the Koog exception is on exception.cause."
        return if (status == 429) RateLimitException(message = message, cause = error) else ProviderException(status, message, error)
    }

    private fun toolCall(index: Int, call: MessagePart.Tool.Call): ToolCall {
        val id = call.id ?: "koog-call-$index"
        return try {
            ToolCall(id, call.tool, json.parseToJsonElement(call.args).jsonObject)
        } catch (e: IllegalArgumentException) {
            ToolCall(id, call.tool, JsonObject(emptyMap()), argumentsError = e.message ?: "arguments are not a JSON object")
        }
    }

    private fun usageOf(meta: ResponseMetaInfo): Usage? {
        val input = meta.inputTokensCount ?: return null
        val output = meta.outputTokensCount ?: return null
        return Usage(input, output)
    }

    private fun finishReasonOf(raw: String?): FinishReason = when (raw?.lowercase()) {
        "stop", "end_turn", "stop_sequence" -> FinishReason.Stop
        "tool_calls", "tool_use", "function_call" -> FinishReason.ToolCalls
        "length", "max_tokens" -> FinishReason.Length
        "content_filter" -> FinishReason.ContentFilter
        else -> FinishReason.Unknown
    }

    private fun opaque(part: MessagePart): ContentPart =
        UnknownContentPart(KOOG_PART, json.encodeToJsonElement(serializer<MessagePart>(), part).jsonObject)

    private fun koogPart(part: ContentPart): MessagePart = when {
        part is TextContentPart -> MessagePart.Text(part.text)
        part.type == KOOG_PART -> json.decodeFromJsonElement(serializer<MessagePart>(), part.payload())
        else -> throw IllegalArgumentException(
            "Content part type '${part.type}' has no Koog message part. Send text, or parts this bridge returned.",
        )
    }

    private fun requestPart(part: ContentPart): MessagePart.RequestPart =
        koogPart(part) as? MessagePart.RequestPart
            ?: throw IllegalArgumentException("Content part '${part.type}' is a Koog response part and cannot be sent in a user message.")

    private fun responsePart(part: ContentPart): MessagePart.ResponsePart =
        koogPart(part) as? MessagePart.ResponsePart
            ?: throw IllegalArgumentException("Content part '${part.type}' is a Koog request part and cannot be sent in an assistant message.")
}
