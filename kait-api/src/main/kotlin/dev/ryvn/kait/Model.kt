package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** Tool name, description, and JSON schema as sent to the model. A plain class: changed copies come from the `with` functions. */
public class ToolSpec(
    /** Tool name the model calls. */
    public val name: String,
    /** Description shown to the model. */
    public val description: String,
    /** JSON schema object describing tool arguments. */
    public val parameters: JsonObject,
) {
    /** Returns a copy with [name] replaced. */
    public fun withName(name: String): ToolSpec = ToolSpec(name, description, parameters)

    /** Returns a copy with [description] replaced. */
    public fun withDescription(description: String): ToolSpec = ToolSpec(name, description, parameters)

    /** Returns a copy with [parameters] replaced. */
    public fun withParameters(parameters: JsonObject): ToolSpec = ToolSpec(name, description, parameters)

    override fun equals(other: Any?): Boolean =
        other is ToolSpec && name == other.name && description == other.description && parameters == other.parameters

    override fun hashCode(): Int = listOf(name, description, parameters).hashCode()

    override fun toString(): String = "ToolSpec(name=$name, description=$description, parameters=$parameters)"
}

/** One logical model call as seen by middleware and providers; options are set, and changed copies derived, with the `with` functions. */
public class ModelRequest private constructor(
    /** Model this request is addressed to. */
    public val model: ChatModel,
    /** Messages sent to the model in this call, oldest first. */
    public val messages: List<Message>,
    /** Tools offered to the model; the public constructor offers none, and [withTools] sets them. */
    public val tools: List<ToolSpec>,
    /** Current model round, starting at 0. */
    public val step: Int,
    /** Sampling temperature passed to the model; default null leaves the provider default. */
    public val temperature: Double?,
    /** JSON schema constraining the reply, or null for free text. */
    public val responseSchema: JsonObject?,
    /** Name for [responseSchema], or null when unconstrained. */
    public val responseSchemaName: String?,
) {
    /** Request with no tools, step 0, the provider's default temperature, and a free-text reply. */
    public constructor(model: ChatModel, messages: List<Message>) : this(
        model, messages, tools = emptyList(), step = 0, temperature = null, responseSchema = null, responseSchemaName = null,
    )

    /** Returns a copy addressed to [model]. */
    public fun withModel(model: ChatModel): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, responseSchema, responseSchemaName)

    /** Returns a copy with [messages] replaced. */
    public fun withMessages(messages: List<Message>): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, responseSchema, responseSchemaName)

    /** Returns a copy offering [tools]. */
    public fun withTools(tools: List<ToolSpec>): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, responseSchema, responseSchemaName)

    /** Returns a copy with [step] replaced. */
    public fun withStep(step: Int): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, responseSchema, responseSchemaName)

    /** Returns a copy with [temperature] replaced; null leaves the provider default. */
    public fun withTemperature(temperature: Double?): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, responseSchema, responseSchemaName)

    /** Returns a copy whose reply must match [schema] named [name]; pass null for both to allow free text. */
    public fun withResponseSchema(schema: JsonObject?, name: String?): ModelRequest =
        ModelRequest(model, messages, tools, step, temperature, schema, name)

    override fun equals(other: Any?): Boolean =
        other is ModelRequest &&
            model == other.model &&
            messages == other.messages &&
            tools == other.tools &&
            step == other.step &&
            temperature == other.temperature &&
            responseSchema == other.responseSchema &&
            responseSchemaName == other.responseSchemaName

    override fun hashCode(): Int =
        listOf(model, messages, tools, step, temperature, responseSchema, responseSchemaName).hashCode()

    override fun toString(): String =
        "ModelRequest(model=$model, messages=$messages, tools=$tools, step=$step, temperature=$temperature, " +
            "responseSchema=$responseSchema, responseSchemaName=$responseSchemaName)"
}

/** One provider response: assistant message, usage, and finish reason. */
public class ModelResponse private constructor(
    /** Assistant message returned by the model. */
    public val message: Message.Assistant,
    /** Usage reported by the provider, or null when unreported. */
    public val usage: Usage?,
    /** Why this model response finished; check for [FinishReason.Length] truncation. */
    public val finishReason: FinishReason,
    /** Refusal text from the model, or null when the model did not refuse. */
    public val refusal: String?,
) {
    /** Response without a refusal; set one with [withRefusal]. */
    public constructor(
        message: Message.Assistant,
        usage: Usage? = null,
        finishReason: FinishReason = FinishReason.Stop,
    ) : this(message, usage, finishReason, refusal = null)

    /** Returns a copy with [message] replaced. */
    public fun withMessage(message: Message.Assistant): ModelResponse =
        ModelResponse(message, usage, finishReason, refusal)

    /** Returns a copy with [usage] replaced. */
    public fun withUsage(usage: Usage?): ModelResponse = ModelResponse(message, usage, finishReason, refusal)

    /** Returns a copy with [finishReason] replaced. */
    public fun withFinishReason(finishReason: FinishReason): ModelResponse =
        ModelResponse(message, usage, finishReason, refusal)

    /** Returns a copy with [refusal] replaced; null means the model did not refuse. */
    public fun withRefusal(refusal: String?): ModelResponse = ModelResponse(message, usage, finishReason, refusal)

    override fun equals(other: Any?): Boolean =
        other is ModelResponse &&
            message == other.message &&
            usage == other.usage &&
            finishReason == other.finishReason &&
            refusal == other.refusal

    override fun hashCode(): Int = listOf(message, usage, finishReason, refusal).hashCode()

    override fun toString(): String =
        "ModelResponse(message=$message, usage=$usage, finishReason=$finishReason, refusal=$refusal)"
}

/** One streamed provider chunk; empty chunks are heartbeats. */
public class ModelChunk private constructor(
    /** Streamed text fragment; empty by default. */
    public val textDelta: String,
    /** Complete tool calls of this model call, or empty; the last chunk that carries any must carry them all. */
    public val toolCalls: List<ToolCall>,
    /** Usage reported by the provider, or null when unreported. */
    public val usage: Usage?,
    /** Why the model call finished, on the chunk that ends it; null on every other chunk. */
    public val finishReason: FinishReason?,
    /** Streamed refusal fragment, or null when not refusing. */
    public val refusalDelta: String?,
) {
    /** Chunk without a refusal fragment; set one with [withRefusalDelta]. */
    public constructor(
        textDelta: String = "",
        toolCalls: List<ToolCall> = emptyList(),
        usage: Usage? = null,
        finishReason: FinishReason? = null,
    ) : this(textDelta, toolCalls, usage, finishReason, refusalDelta = null)

    /** Returns a copy with [textDelta] replaced. */
    public fun withTextDelta(textDelta: String): ModelChunk =
        ModelChunk(textDelta, toolCalls, usage, finishReason, refusalDelta)

    /** Returns a copy with [toolCalls] replaced. */
    public fun withToolCalls(toolCalls: List<ToolCall>): ModelChunk =
        ModelChunk(textDelta, toolCalls, usage, finishReason, refusalDelta)

    /** Returns a copy with [usage] replaced. */
    public fun withUsage(usage: Usage?): ModelChunk = ModelChunk(textDelta, toolCalls, usage, finishReason, refusalDelta)

    /** Returns a copy with [finishReason] replaced. */
    public fun withFinishReason(finishReason: FinishReason?): ModelChunk =
        ModelChunk(textDelta, toolCalls, usage, finishReason, refusalDelta)

    /** Returns a copy with [refusalDelta] replaced. */
    public fun withRefusalDelta(refusalDelta: String?): ModelChunk =
        ModelChunk(textDelta, toolCalls, usage, finishReason, refusalDelta)

    override fun equals(other: Any?): Boolean =
        other is ModelChunk &&
            textDelta == other.textDelta &&
            toolCalls == other.toolCalls &&
            usage == other.usage &&
            finishReason == other.finishReason &&
            refusalDelta == other.refusalDelta

    override fun hashCode(): Int = listOf(textDelta, toolCalls, usage, finishReason, refusalDelta).hashCode()

    override fun toString(): String =
        "ModelChunk(textDelta=$textDelta, toolCalls=$toolCalls, usage=$usage, finishReason=$finishReason, " +
            "refusalDelta=$refusalDelta)"
}

/**
 * Provider interface: complete and stream model calls. What an implementation must honour:
 * - a failed call throws [ProviderException] (KAIT-E301), with a null `statusCode` when no response arrived, and a
 *   rate limit throws [RateLimitException] (KAIT-E302); the built-in retry repeats only those two (rate limits, and
 *   provider failures with no status, 408, 409 or a 5xx status), so any other exception ends the call;
 * - a refusal goes in [ModelResponse.refusal] or [ModelChunk.refusalDelta], never in the text; the agent turns it into
 *   [ModelRefusalException];
 * - usage is reported when the provider gives it, and null usage counts as zero tokens;
 * - a call is cancellable: the agent cancels it on a timeout or when the run is cancelled.
 */
public interface ChatModel {
    /** Short provider identifier; defaults to "custom". */
    public val providerKind: String get() = "custom"

    /**
     * Experimental: the model's name as the provider takes it, such as `gpt-6-luna`, or null when this model does not
     * say. The agent manifest holds it, so a run shows which model it was set up with. It is stored with the run: never
     * put a key, a URL or anything about a user in it.
     */
    @ExperimentalKaitApi
    public val modelName: String? get() = null

    /** Performs one model call and returns the full response; failures follow the [ChatModel] contract. */
    public suspend fun complete(request: ModelRequest): ModelResponse

    /**
     * Streams one model call as a cold flow: each collection is a new provider call. Text deltas are joined in order,
     * the last chunk with tool calls must carry the complete list, and the last non-null usage and finish reason win.
     * Providers may emit empty heartbeat chunks while tool arguments stream in; they carry no text. A stream that ends
     * without a finish reason completes as [FinishReason.Stop] ([FinishReason.ToolCalls] when it carried tool calls),
     * never as truncated, so emit [FinishReason.Length] when the provider cut the reply. Failures follow the
     * [ChatModel] contract.
     */
    public fun stream(request: ModelRequest): Flow<ModelChunk>
}
