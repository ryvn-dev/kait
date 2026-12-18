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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

public sealed interface FakeStep {
    public data class Reply(
        public val text: String,
        public val usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
        public val chunks: List<String>? = null,
        public val finishReason: FinishReason = FinishReason.STOP,
        public val refusal: String? = null,
    ) : FakeStep

    public data class ToolCallStep(
        public val name: String,
        public val arguments: JsonObject = buildJsonObject { },
        public val id: String? = null,
        public val text: String = "",
        public val usage: Usage = Usage(inputTokens = 10, outputTokens = 5),
        public val argumentsError: String? = null,
        public val finishReason: FinishReason = FinishReason.TOOL_CALLS,
    ) : FakeStep

    public data class Error(public val exception: Throwable) : FakeStep

    public companion object {
        public fun reply(text: String): FakeStep = Reply(text)
        public fun replyChunks(vararg chunks: String): FakeStep =
            Reply(chunks.joinToString(""), chunks = chunks.toList())

        public fun toolCall(name: String, arguments: JsonObject = buildJsonObject { }): FakeStep =
            ToolCallStep(name, arguments)

        public fun error(exception: Throwable): FakeStep = Error(exception)
    }
}

/** Scripted [ChatModel] for offline tests; records every request in [requests]. */
public class FakeModel private constructor(
    private val steps: ConcurrentLinkedQueue<FakeStep>?,
    private val handler: (suspend (ModelRequest) -> ModelResponse)?,
) : ChatModel {

    override val providerKind: String = "fake"

    public constructor(steps: List<FakeStep>) : this(ConcurrentLinkedQueue(steps), null)

    public constructor(handler: suspend (ModelRequest) -> ModelResponse) : this(null, handler)

    private val recorded = mutableListOf<ModelRequest>()
    private val callCounter = AtomicInteger(0)

    public val requests: List<ModelRequest>
        get() = synchronized(recorded) { recorded.toList() }

    override suspend fun complete(request: ModelRequest): ModelResponse {
        record(request)
        handler?.let { return it(request) }
        return when (val step = nextStep()) {
            is FakeStep.Reply -> ModelResponse(
                Message.Assistant(step.text),
                step.usage,
                step.finishReason,
                refusal = step.refusal,
            )
            is FakeStep.ToolCallStep -> ModelResponse(
                Message.Assistant(step.text, listOf(step.toToolCall())),
                step.usage,
                step.finishReason,
            )
            is FakeStep.Error -> throw step.exception
        }
    }

    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        record(request)
        if (handler != null) {
            val response = handler(request)
            if (response.message.text.isNotEmpty()) {
                emit(ModelChunk(textDelta = response.message.text))
            }
            response.refusal?.let { emit(ModelChunk(refusalDelta = it)) }
            emit(
                ModelChunk(
                    toolCalls = response.message.toolCalls,
                    usage = response.usage,
                    finishReason = response.finishReason,
                ),
            )
            return@flow
        }
        when (val step = nextStep()) {
            is FakeStep.Reply -> {
                val chunks = step.chunks ?: defaultChunks(step.text)
                for (chunk in chunks) emit(ModelChunk(textDelta = chunk))
                step.refusal?.let { emit(ModelChunk(refusalDelta = it)) }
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

    private fun record(request: ModelRequest) {
        synchronized(recorded) { recorded += request }
    }

    private fun nextStep(): FakeStep =
        steps?.poll()
            ?: throw IllegalStateException(
                "FakeModel script exhausted: no step left for model call " +
                    "#${callCounter.incrementAndGet()}. Add more scripted steps.",
            )

    private fun FakeStep.ToolCallStep.toToolCall(): ToolCall =
        ToolCall(
            id = id ?: "call_${callCounter.incrementAndGet()}",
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

    public companion object {
        public fun scripted(vararg replies: String): FakeModel =
            FakeModel(replies.map { FakeStep.Reply(it) })

        public fun ofSteps(vararg steps: FakeStep): FakeModel =
            FakeModel(steps.toList())
    }
}
