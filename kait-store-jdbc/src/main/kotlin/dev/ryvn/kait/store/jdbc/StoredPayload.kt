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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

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

internal fun decodePayload(conversationId: String, payload: String, table: String = "kait_conversations"): List<Message> {
    val row = StoredRow(table, "conversation '$conversationId'")
    val root = row.open(payload, PAYLOAD_FORMAT)
    return try {
        payloadJson.decodeFromJsonElement(StoredPayload.serializer(), root).messages.map { it.toMessage() }
    } catch (malformed: IllegalArgumentException) {
        // The decoder's message can quote the conversation, so only its type is kept.
        row.unreadable("has messages that format $PAYLOAD_FORMAT does not allow (${malformed::class.simpleName})")
    }
}

/** These arguments with each number encoded as it was written, not as the Long or Double it reads as. */
private fun JsonObject.asWritten(): JsonObject = JsonObject(mapValues { asWritten(it.value) })

private fun asWritten(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> element.asWritten()
    is JsonArray -> JsonArray(element.map(::asWritten))
    is JsonPrimitive -> if (element.isString || element is JsonNull) element else JsonUnquotedLiteral(element.content)
}

private fun Message.toStored(): StoredMessage = when (this) {
    is Message.System -> StoredMessage.System(text)
    is Message.User -> StoredMessage.User(text, parts.map { it.toJson() })
    is Message.Assistant -> StoredMessage.Assistant(
        text,
        toolCalls.map { StoredToolCall(it.id, it.name, it.arguments.asWritten(), it.argumentsError) },
        parts.map { it.toJson() },
    )
    is Message.ToolOutput -> StoredMessage.ToolResult(toolCallId, text, isError, toolName)
}

private fun StoredMessage.toMessage(): Message = when (this) {
    is StoredMessage.System -> Message.System(text)
    is StoredMessage.User -> Message.User(text, parts.map { contentPartFromJson(it) })
    is StoredMessage.Assistant -> Message.Assistant(
        text,
        toolCalls.map { ToolCall(it.id, it.name, it.arguments, it.argumentsError) },
        parts.map { contentPartFromJson(it) },
    )
    is StoredMessage.ToolResult -> Message.ToolOutput(toolCallId, text, isError, toolName)
}
