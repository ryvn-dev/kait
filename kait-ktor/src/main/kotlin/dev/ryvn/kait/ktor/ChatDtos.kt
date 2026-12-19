package dev.ryvn.kait.ktor

import dev.ryvn.kait.Usage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Request body for the chat routes; [conversationId] is namespaced under the authenticated principal. */
@Serializable
public data class ChatRequest(
    /** User message for this turn; must not be blank. */
    public val message: String,
    /** Client conversation id, namespaced under the principal; null or blank runs stateless with no history. */
    public val conversationId: String? = null,
)

/** Response body for `POST` chat and the SSE `completed` event. */
@Serializable
public data class ChatResponse(
    /** Final answer text. */
    public val text: String,
    /** Wire finish reason, e.g. `STOP`, `TOOL_CALLS`, or `LENGTH` for a truncated answer. */
    public val finishReason: String,
    /** Token usage for the run; defaults to null when omitted. */
    public val usage: Usage? = null,
    /** Id of the run that emitted this event; empty when not assigned. */
    public val runId: String = "",
    /** Unique id of this event within its run; empty when not assigned. */
    public val eventId: String = "",
    /** Position of this event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Event payload schema version; current version is 2. */
    public val schemaVersion: Int = 2,
)

@Serializable
/** Structured error detail inside [KaitErrorResponse]. */
public data class KaitError(
    /** Machine-readable error category, e.g. `rate_limited` or `unauthorized`. */
    public val type: String,
    /** Human-readable error summary, safe to show to clients. */
    public val message: String,
    /** Whether retrying the same request may succeed. */
    public val retryable: Boolean,
    /** Stable KAIT error code when the failure has one, else null. */
    public val code: String? = null,
)

/** Structured error body: `{"error":{"type":...,"message":...,"retryable":...}}`. */
@Serializable
public data class KaitErrorResponse(
    /** The structured error detail. */
    public val error: KaitError,
)

@Serializable
/** Payload of the SSE `token` event: one streamed text chunk. */
public data class ChatTokenEvent(
    /** Streamed text chunk to append to the answer so far. */
    public val text: String,
    /** Id of the run that emitted this event; empty when not assigned. */
    public val runId: String = "",
    /** Unique id of this event within its run; empty when not assigned. */
    public val eventId: String = "",
    /** Position of this event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Event payload schema version; current version is 2. */
    public val schemaVersion: Int = 2,
)

@Serializable
/** Payload of the SSE `tool_started` event. */
public data class ChatToolStartedEvent(
    /** Provider-assigned id of the tool call. */
    public val id: String,
    /** Registered tool name. */
    public val name: String,
    /** Tool arguments; null unless `exposeToolPayloads` is enabled. */
    public val arguments: JsonObject? = null,
    /** Id of the run that emitted this event; empty when not assigned. */
    public val runId: String = "",
    /** Unique id of this event within its run; empty when not assigned. */
    public val eventId: String = "",
    /** Position of this event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Event payload schema version; current version is 2. */
    public val schemaVersion: Int = 2,
)

@Serializable
/** Payload of the SSE `tool_finished` event. */
public data class ChatToolFinishedEvent(
    /** Provider-assigned id of the tool call. */
    public val id: String,
    /** Registered tool name. */
    public val name: String,
    /** Raw tool result text; null unless `exposeToolPayloads` is enabled. */
    public val result: String? = null,
    /** True when the tool returned an error result or failed. */
    public val isError: Boolean,
    /** Tool-call outcome name for this call; defaults to `Failed` when [isError], else `Completed`. */
    public val outcome: String = if (isError) "Failed" else "Completed",
    /** Id of the run that emitted this event; empty when not assigned. */
    public val runId: String = "",
    /** Unique id of this event within its run; empty when not assigned. */
    public val eventId: String = "",
    /** Position of this event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Event payload schema version; current version is 2. */
    public val schemaVersion: Int = 2,
)
