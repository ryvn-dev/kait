package dev.ryvn.kait.ktor

import dev.ryvn.kait.Usage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Request body for the chat routes; [conversationId] is namespaced under the authenticated principal. */
@Serializable
public data class ChatRequest(
    public val message: String,
    public val conversationId: String? = null,
)

/** Response body for `POST` chat and the SSE `completed` event. */
@Serializable
public data class ChatResponse(
    public val text: String,
    public val finishReason: String,
    public val usage: Usage? = null,
)

@Serializable
public data class KaitError(
    public val type: String,
    public val message: String,
    public val retryable: Boolean,
    public val code: String? = null,
)

/** Structured error body: `{"error":{"type":...,"message":...,"retryable":...}}`. */
@Serializable
public data class KaitErrorResponse(
    public val error: KaitError,
)

@Serializable
public data class ChatTokenEvent(
    public val text: String,
)

@Serializable
public data class ChatToolStartedEvent(
    public val id: String,
    public val name: String,
    public val arguments: JsonObject? = null,
)

@Serializable
public data class ChatToolFinishedEvent(
    public val id: String,
    public val name: String,
    public val result: String? = null,
    public val isError: Boolean,
    public val outcome: String = if (isError) "Failed" else "Completed",
)
