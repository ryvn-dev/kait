@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ContentPart
import dev.ryvn.kait.Message
import dev.ryvn.kait.contentPartFromJson
import dev.ryvn.kait.toJson
import dev.ryvn.kait.ToolCall
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val PAYLOAD_FORMAT: Int = 1

private val payloadJson = Json {
    encodeDefaults = true
    classDiscriminator = "type"
}

@Serializable
private data class StoredPayload(val format: Int, val messages: List<StoredMessage>)

@Serializable
private sealed interface StoredMessage {
    @Serializable
    @SerialName("system")
    data class System(val text: String) : StoredMessage

    @Serializable
    @SerialName("user")
    data class User(val text: String, val parts: List<JsonObject> = emptyList()) : StoredMessage

    @Serializable
    @SerialName("assistant")
    data class Assistant(
        val text: String,
        val toolCalls: List<StoredToolCall>,
        val parts: List<JsonObject> = emptyList(),
    ) : StoredMessage

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val toolCallId: String,
        val text: String,
        val isError: Boolean,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val toolName: String? = null,
    ) : StoredMessage
}

@Serializable
private data class StoredToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val argumentsError: String? = null,
)

internal fun encodePayload(messages: List<Message>): String =
    payloadJson.encodeToString(StoredPayload.serializer(), StoredPayload(PAYLOAD_FORMAT, messages.map { it.toStored() }))

internal fun decodePayload(conversationId: String, payload: String): List<Message> {
    val root = payloadJson.parseToJsonElement(payload).jsonObject
    val format = root["format"]?.jsonPrimitive?.intOrNull
    check(format == PAYLOAD_FORMAT) {
        "Stored conversation '$conversationId' has payload format $format, but this kait-store-jdbc reads only " +
            "format $PAYLOAD_FORMAT. Use the kait-store-jdbc version that wrote it, or convert the row."
    }
    return payloadJson.decodeFromJsonElement(StoredPayload.serializer(), root).messages.map { it.toMessage() }
}

private fun Message.toStored(): StoredMessage = when (this) {
    is Message.System -> StoredMessage.System(text)
    is Message.User -> StoredMessage.User(text, parts.map { it.toJson() })
    is Message.Assistant -> StoredMessage.Assistant(
        text,
        toolCalls.map { StoredToolCall(it.id, it.name, it.arguments, it.argumentsError) },
        parts.map { it.toJson() },
    )
    is Message.ToolResult -> StoredMessage.ToolResult(toolCallId, text, isError, toolName)
}

private fun StoredMessage.toMessage(): Message = when (this) {
    is StoredMessage.System -> Message.System(text)
    is StoredMessage.User -> Message.User(text, parts.map { contentPartFromJson(it) })
    is StoredMessage.Assistant -> Message.Assistant(
        text,
        toolCalls.map { ToolCall(it.id, it.name, it.arguments, it.argumentsError) },
        parts.map { contentPartFromJson(it) },
    )
    is StoredMessage.ToolResult -> Message.ToolResult(toolCallId, text, isError, toolName)
}
