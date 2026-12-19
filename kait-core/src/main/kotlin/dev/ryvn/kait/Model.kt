package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

public data class ToolSpec(
    public val name: String,
    public val description: String,
    public val parameters: JsonObject,
)

public data class ModelRequest(
    public val model: ChatModel,
    public val messages: List<Message>,
    public val tools: List<ToolSpec> = emptyList(),
    public val step: Int = 0,
    public val temperature: Double? = null,
    public val responseSchema: JsonObject? = null,
    public val responseSchemaName: String? = null,
)

public data class ModelResponse(
    public val message: Message.Assistant,
    public val usage: Usage? = null,
    public val finishReason: FinishReason = FinishReason.Stop,
    public val refusal: String? = null,
)

public data class ModelChunk(
    public val textDelta: String = "",
    public val toolCalls: List<ToolCall> = emptyList(),
    public val usage: Usage? = null,
    public val finishReason: FinishReason? = null,
    public val refusalDelta: String? = null,
)

public interface ChatModel {
    public val providerKind: String get() = "custom"

    public suspend fun complete(request: ModelRequest): ModelResponse
    /** Providers may emit empty heartbeat chunks while tool arguments stream in; they carry no text. */
    public fun stream(request: ModelRequest): Flow<ModelChunk>
}
