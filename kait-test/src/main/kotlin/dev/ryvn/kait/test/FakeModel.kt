package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** One scripted model outcome, consumed in order by [FakeModel] complete/stream calls. Each kind is a plain class: changed copies come from the `with` functions. */
public sealed interface FakeStep {
    /** Scripted assistant reply; streamed as [chunks] when given, else word by word. */
    public class Reply(
        /** Full reply text returned by complete and joined from streamed chunks. */
        public val text: String,
        /** Token usage reported with this reply. */
        public val usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
        /** Finish reason reported with this reply. */
        public val finishReason: FinishReason = FinishReason.Stop,
        /** Refusal text reported alongside [text], or null for none. */
        public val refusal: String? = null,
        /** Explicit stream chunks; null splits [text] by word, empty emits no text chunk. */
        public val chunks: List<String>? = null,
    ) : FakeStep {
        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [usage] replaced. */
        public fun withUsage(usage: Usage): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [finishReason] replaced. */
        public fun withFinishReason(finishReason: FinishReason): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [refusal] replaced. */
        public fun withRefusal(refusal: String?): Reply = Reply(text, usage, finishReason, refusal, chunks)

        /** Returns a copy with [chunks] replaced. */
        public fun withChunks(chunks: List<String>?): Reply = Reply(text, usage, finishReason, refusal, chunks)

        override fun equals(other: Any?): Boolean =
            other is Reply &&
                text == other.text &&
                usage == other.usage &&
                finishReason == other.finishReason &&
                refusal == other.refusal &&
                chunks == other.chunks

        override fun hashCode(): Int = listOf(text, usage, finishReason, refusal, chunks).hashCode()

        override fun toString(): String =
            "Reply(text=$text, usage=$usage, finishReason=$finishReason, refusal=$refusal, chunks=$chunks)"
    }

    /** Scripted assistant turn issuing one tool call. */
    public class ToolCallStep(
        /** Tool-call id; null generates call_N. */
        public val id: String? = null,
        /** Name of the tool the model calls. */
        public val name: String,
        /** Tool-call arguments as a JSON object. */
        public val arguments: JsonObject = buildJsonObject { },
        /** Simulates malformed tool arguments with this parse error, or null for valid arguments. */
        public val argumentsError: String? = null,
        /** Assistant text accompanying the tool call. */
        public val text: String = "",
        /** Token usage reported with this turn. */
        public val usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
        /** Finish reason reported with this turn. */
        public val finishReason: FinishReason = FinishReason.ToolCalls,
    ) : FakeStep {
        /** Returns a copy with [id] replaced. */
        public fun withId(id: String?): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [name] replaced. */
        public fun withName(name: String): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [arguments] replaced. */
        public fun withArguments(arguments: JsonObject): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [argumentsError] replaced. */
        public fun withArgumentsError(argumentsError: String?): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [text] replaced. */
        public fun withText(text: String): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [usage] replaced. */
        public fun withUsage(usage: Usage): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        /** Returns a copy with [finishReason] replaced. */
        public fun withFinishReason(finishReason: FinishReason): ToolCallStep =
            ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)

        override fun equals(other: Any?): Boolean =
            other is ToolCallStep &&
                id == other.id &&
                name == other.name &&
                arguments == other.arguments &&
                argumentsError == other.argumentsError &&
                text == other.text &&
                usage == other.usage &&
                finishReason == other.finishReason

        override fun hashCode(): Int = listOf(id, name, arguments, argumentsError, text, usage, finishReason).hashCode()

        override fun toString(): String =
            "ToolCallStep(id=$id, name=$name, arguments=$arguments, argumentsError=$argumentsError, text=$text, " +
                "usage=$usage, finishReason=$finishReason)"
    }

    /** Scripted failure: [exception] is thrown as-is from complete, or from stream on collection. */
    public class Error(
        /** Throwable thrown when this step is consumed. */
        public val exception: Throwable,
    ) : FakeStep {
        override fun equals(other: Any?): Boolean = other is Error && exception == other.exception

        override fun hashCode(): Int = exception.hashCode()

        override fun toString(): String = "Error(exception=$exception)"
    }

    /** Factories for common [FakeStep]s. */
    public companion object {
        /** A [Reply] with default usage and finish reason. */
        public fun reply(text: String): FakeStep = Reply(text)

        /** A [Reply] streamed as exactly [chunks], with their concatenation as its text. */
        public fun replyChunks(vararg chunks: String): FakeStep =
            Reply(chunks.joinToString(""), chunks = chunks.toList())

        /** A [ToolCallStep] for [name] with [arguments] and a generated id. */
        public fun toolCall(name: String, arguments: JsonObject = buildJsonObject { }): FakeStep =
            ToolCallStep(name = name, arguments = arguments)

        /**
         * A [ToolCallStep] for [name] with its arguments written as JSON text, such as `{"city":"Oslo"}`. Text that is
         * not a JSON object throws IllegalArgumentException here, while the script is built. To script arguments the
         * model got wrong, use [ToolCallStep.argumentsError].
         */
        public fun toolCall(name: String, argumentsJson: String): FakeStep {
            val arguments = try {
                Json.parseToJsonElement(argumentsJson)
            } catch (e: SerializationException) {
                throw IllegalArgumentException(scriptedArguments(name, "is not valid JSON", argumentsJson), e)
            }
            require(!hasUnquotedText(arguments)) { scriptedArguments(name, "has text without quotes", argumentsJson) }
            require(arguments is JsonObject) { scriptedArguments(name, "is not a JSON object", argumentsJson) }
            return ToolCallStep(name = name, arguments = arguments)
        }

        private fun scriptedArguments(name: String, problem: String, json: String): String =
            "FakeStep.toolCall(\"$name\", ...): the arguments text $problem: $json. Write an object, such as {\"city\":\"Oslo\"}; " +
                "to script arguments the model got wrong, use FakeStep.ToolCallStep(name, argumentsError = ...)."

        /** An [Error] step throwing [exception]. */
        public fun error(exception: Throwable): FakeStep = Error(exception)
    }
}

private val jsonLiteral = Regex("""true|false|null|-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

/** True for a value the parser lets through unquoted that JSON does not, such as `{"city": Oslo}`. */
private fun hasUnquotedText(element: JsonElement): Boolean = when (element) {
    is JsonObject -> element.values.any(::hasUnquotedText)
    is JsonArray -> element.any(::hasUnquotedText)
    is JsonPrimitive -> !element.isString && !jsonLiteral.matches(element.content)
}

/**
 * Scripted [ChatModel] for offline tests; records every request in [requests]. Prefer [scripted] for plain replies and
 * [ofSteps] for tool calls, errors or usage; use the list constructor when the steps are built as a list, and the
 * handler constructor only when a reply depends on the request. Safe to share across concurrent calls, but scripted
 * steps are then assigned in arrival order and a handler may run concurrently.
 */
public class FakeModel private constructor(
    private val steps: ConcurrentLinkedQueue<FakeStep>?,
    private val handler: (suspend (ModelRequest) -> ModelResponse)?,
) : ChatModel {

    /** Provider kind reported in the agent manifest; always `fake`. */
    override val providerKind: String = "fake"

    /** Model consuming [steps] in order, one per complete call or stream collection, across both. */
    public constructor(steps: List<FakeStep>) : this(ConcurrentLinkedQueue(steps), null)

    /** Model answering every call with [handler]; stream derives its chunks from the handler response. */
    public constructor(handler: suspend (ModelRequest) -> ModelResponse) : this(null, handler)

    private val recorded = mutableListOf<ModelRequest>()
    private val toolCallIds = AtomicInteger(0)

    /** Snapshot copy of every request received so far, including failed and exhausted calls; safe to read from any thread. */
    public val requests: List<ModelRequest>
        get() = synchronized(recorded) { recorded.toList() }

    /** Scripted steps no call has taken yet: 0 when the run used the whole script, and always 0 with a handler. */
    public val remainingSteps: Int
        get() = steps?.size ?: 0

    /** Records [request], then returns the next scripted step or handler response; throws the scripted exception as-is, or IllegalStateException when the script is exhausted. */
    override suspend fun complete(request: ModelRequest): ModelResponse {
        val call = record(request)
        handler?.let { return it(request) }
        return when (val step = nextStep(call)) {
            is FakeStep.Reply -> ModelResponse(
                Message.Assistant(step.text),
                step.usage,
                step.finishReason,
            )
                .withRefusal(step.refusal)
            is FakeStep.ToolCallStep -> ModelResponse(
                Message.Assistant(step.text, listOf(step.toToolCall())),
                step.usage,
                step.finishReason,
            )
            is FakeStep.Error -> throw step.exception
        }
    }

    /** Cold flow: records [request] and consumes one step (or invokes the handler) per collection; cancelling collection does not refund the step. */
    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        val call = record(request)
        if (handler != null) {
            val response = handler(request)
            if (response.message.text.isNotEmpty()) {
                emit(ModelChunk(textDelta = response.message.text))
            }
            response.refusal?.let { emit(ModelChunk().withRefusalDelta(it)) }
            emit(
                ModelChunk(
                    toolCalls = response.message.toolCalls,
                    usage = response.usage,
                    finishReason = response.finishReason,
                ),
            )
            return@flow
        }
        when (val step = nextStep(call)) {
            is FakeStep.Reply -> {
                val chunks = step.chunks ?: defaultChunks(step.text)
                for (chunk in chunks) emit(ModelChunk(textDelta = chunk))
                step.refusal?.let { emit(ModelChunk().withRefusalDelta(it)) }
                emit(ModelChunk(usage = step.usage, finishReason = step.finishReason))
            }
            is FakeStep.ToolCallStep -> {
                if (step.text.isNotEmpty()) emit(ModelChunk(textDelta = step.text))
                emit(
                    ModelChunk(
                        toolCalls = listOf(step.toToolCall()),
                        usage = step.usage,
                        finishReason = step.finishReason,
                    ),
                )
            }
            is FakeStep.Error -> throw step.exception
        }
    }

    private fun record(request: ModelRequest): Int = synchronized(recorded) {
        recorded += request
        recorded.size
    }

    private fun nextStep(call: Int): FakeStep =
        steps?.poll()
            ?: throw IllegalStateException(
                "FakeModel script exhausted: no step left for model call #$call. Add more scripted steps.",
            )

    private fun FakeStep.ToolCallStep.toToolCall(): ToolCall =
        ToolCall(
            id = id ?: "call_${toolCallIds.incrementAndGet()}",
            name = name,
            arguments = arguments,
            argumentsError = argumentsError,
        )

    private fun defaultChunks(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        return text.split(" ").mapIndexed { index, word ->
            if (index == 0) word else " $word"
        }
    }

    /** Factories for scripted [FakeModel]s. */
    public companion object {
        /** Model replying with [replies] in order, one per call. */
        public fun scripted(vararg replies: String): FakeModel =
            FakeModel(replies.map { FakeStep.Reply(it) })

        /** Model consuming [steps] in order, one per call. */
        public fun ofSteps(vararg steps: FakeStep): FakeModel =
            FakeModel(steps.toList())
    }
}
