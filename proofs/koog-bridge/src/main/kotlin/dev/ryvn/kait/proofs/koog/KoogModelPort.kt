@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

/**
 * Kait [ModelPort] over a Koog [PromptExecutorAPI]: each [complete] is one Koog `execute` call, and each collection
 * of [stream] one Koog `executeStreaming` call, offering the request's tools with [params] and the request's
 * temperature, with Koog failures rethrown as Kait provider errors.
 */
public class KoogModelPort(
    private val executor: PromptExecutorAPI,
    private val model: LLModel,
    private val params: LLMParams = LLMParams(),
    private val promptId: String = "kait",
) : ModelPort {
    /** Nothing beyond cancellation: no run meters, checks or bounds this call. */
    override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Unmanaged

    override suspend fun complete(request: ModelPortRequest): ModelResponse {
        val descriptors = request.tools.map(KoogSchemas::toDescriptor)
        val prompt = prompt(request)
        val reply = try {
            executor.execute(prompt, model, descriptors)
        } catch (e: Exception) {
            throw kaitFailure(e)
        }
        return KoogMessages.fromKoog(reply)
    }

    /**
     * Text deltas are sent as they arrive; a text part Koog sends only as a complete frame is sent whole. The last
     * chunk carries the completed tool calls, and the usage and finish reason of Koog's end frame. Reasoning frames
     * are dropped: a chunk has no field for them, though [complete] returns them as content parts.
     */
    override fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
        val descriptors = request.tools.map(KoogSchemas::toDescriptor)
        val prompt = prompt(request)
        val frames = try {
            executor.executeStreaming(prompt, model, descriptors)
        } catch (e: Exception) {
            throw kaitFailure(e)
        }
        val calls = mutableListOf<ToolCall>()
        var end: StreamFrame.End? = null
        var textSinceComplete = false
        frames.catch { e -> throw if (e is Exception) kaitFailure(e) else e }.collect { frame ->
            when (frame) {
                is StreamFrame.TextDelta -> if (frame.text.isNotEmpty()) {
                    textSinceComplete = true
                    emit(ModelChunk(textDelta = frame.text))
                }
                is StreamFrame.TextComplete -> {
                    if (!textSinceComplete && frame.text.isNotEmpty()) emit(ModelChunk(textDelta = frame.text))
                    textSinceComplete = false
                }
                is StreamFrame.ToolCallComplete ->
                    calls += KoogMessages.toolCall(calls.size, MessagePart.Tool.Call(frame.id, frame.name, frame.content))
                is StreamFrame.End -> end = frame
                else -> Unit
            }
        }
        val ended = end
        emit(
            ModelChunk(
                toolCalls = calls.toList(),
                usage = ended?.let { KoogMessages.usageOf(it.metaInfo) },
                finishReason = ended?.let { KoogMessages.finishReasonOf(it.finishReason) },
            ),
        )
    }

    private fun prompt(request: ModelPortRequest): Prompt {
        val callParams = request.temperature?.let { params.copy(temperature = it) } ?: params
        return Prompt(KoogMessages.toKoog(request.messages), promptId, callParams)
    }

    private fun kaitFailure(error: Exception): Exception =
        if (error is CancellationException || error is KaitException) error else KoogMessages.providerFailure(error)
}
