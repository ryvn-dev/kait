package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** Tool name, description, and JSON schema as sent to the model. */
public data class ToolSpec(
    /** Name of the tool or entry. */
    public val name: String,
    /** Description shown to the model or caller. */
    public val description: String,
    /** JSON schema object describing tool arguments. */
    public val parameters: JsonObject,
)

/** One logical model call as seen by middleware and providers. */
public data class ModelRequest(
    /** Model this request is addressed to. */
    public val model: ChatModel,
    /** Conversation messages for this state, result, or failure. */
    public val messages: List<Message>,
    /** Tools offered to the model; empty by default. */
    public val tools: List<ToolSpec> = emptyList(),
    /** Current model round, starting at 0. */
    public val step: Int = 0,
    /** Sampling temperature passed to the model; default null leaves the provider default. */
    public val temperature: Double? = null,
    /** JSON schema constraining the reply, or null for free text. */
    public val responseSchema: JsonObject? = null,
    /** Name for [responseSchema], or null when unconstrained. */
    public val responseSchemaName: String? = null,
)

/** One provider response: assistant message, usage, and finish reason. */
public data class ModelResponse(
    /** Assistant message returned by the model. */
    public val message: Message.Assistant,
    /** Usage reported by the provider, or null when unreported. */
    public val usage: Usage? = null,
    /** Why the final model response finished; check for Length truncation. */
    public val finishReason: FinishReason = FinishReason.Stop,
    /** Refusal text from the model, or null when the model did not refuse. */
    public val refusal: String? = null,
)

/** One streamed provider chunk; empty chunks are heartbeats. */
public data class ModelChunk(
    /** Streamed text fragment; empty by default. */
    public val textDelta: String = "",
    /** Tool calls carried by this message or chunk; empty by default. */
    public val toolCalls: List<ToolCall> = emptyList(),
    /** Usage reported by the provider, or null when unreported. */
    public val usage: Usage? = null,
    /** Why the final model response finished; check for Length truncation. */
    public val finishReason: FinishReason? = null,
    /** Streamed refusal fragment, or null when not refusing. */
    public val refusalDelta: String? = null,
)

/** Provider interface: complete and stream model calls. */
public interface ChatModel {
    /** Short provider identifier; defaults to "custom". */
    public val providerKind: String get() = "custom"

    /** Performs one model call and returns the full response. */
    public suspend fun complete(request: ModelRequest): ModelResponse
    /** Providers may emit empty heartbeat chunks while tool arguments stream in; they carry no text. */
    public fun stream(request: ModelRequest): Flow<ModelChunk>
}
