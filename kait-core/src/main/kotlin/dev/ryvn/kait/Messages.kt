package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
public sealed interface Message {
    @Serializable
    public data class System(public val text: String) : Message
    @Serializable
    public data class User(public val text: String) : Message
    @Serializable
    public data class Assistant(
        public val text: String,
        public val toolCalls: List<ToolCall> = emptyList(),
    ) : Message

    @Serializable
    public data class ToolResult(
        public val toolCallId: String,
        public val text: String,
        public val isError: Boolean = false,
    ) : Message
}

@Serializable
public data class ToolCall(
    public val id: String,
    public val name: String,
    public val arguments: JsonObject,
    public val argumentsError: String? = null,
)

@Serializable
public data class Usage(
    public val inputTokens: Int = 0,
    public val outputTokens: Int = 0,
) {
    public val totalTokens: Int get() = inputTokens + outputTokens

    public operator fun plus(other: Usage): Usage =
        Usage(inputTokens + other.inputTokens, outputTokens + other.outputTokens)
}

public enum class FinishReason {
    Stop,
    ToolCalls,
    Length,
    ContentFilter,
    Unknown,
}

public data class AgentState(
    public val messages: List<Message>,
    public val step: Int = 0,
    public val usage: Usage = Usage(),
)

public data class AgentResult(
    public val text: String,
    public val messages: List<Message>,
    public val usage: Usage,
    public val finishReason: FinishReason,
    public val runId: String = "",
    public val providerAttempts: Int = 0,
)

/** [value] is the validated model output; an `afterAgent` rewrite changes result text and saved history, not [value]. */
public data class StructuredResult<T>(
    public val value: T,
    public val usage: Usage,
    public val runId: String,
)

public enum class ToolCallOutcome {
    Completed,
    Failed,
    Rejected,
    Cancelled,
}

public sealed interface AgentEvent {
    public data class Token(public val text: String) : AgentEvent
    public data class ToolStarted(
        public val id: String,
        public val name: String,
        public val arguments: JsonObject,
    ) : AgentEvent
    public data class ToolFinished(
        public val id: String,
        public val name: String,
        public val result: String,
        public val isError: Boolean,
        public val outcome: ToolCallOutcome =
            if (isError) ToolCallOutcome.Failed else ToolCallOutcome.Completed,
    ) : AgentEvent

    public data class Completed(
        public val text: String,
        public val usage: Usage,
        public val finishReason: FinishReason,
    ) : AgentEvent
}
