package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutorAPI
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

val testModel: LLModel = LLModel(LLMProvider.OpenAI, "scripted-model")

/** One `execute` call the bridge made. */
class ExecuteCall(val prompt: Prompt, val model: LLModel, val tools: List<ToolDescriptor>)

/** Offline Koog executor: answers each `execute` with the next scripted step and records what it was sent. */
class ScriptedPromptExecutor(vararg steps: suspend (Prompt) -> Message.Assistant) : PromptExecutorAPI {
    private val remaining = ArrayDeque(steps.toList())
    val calls: MutableList<ExecuteCall> = mutableListOf()
    var streamingCalls: Int = 0
        private set

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        calls += ExecuteCall(prompt, model, tools)
        val step = remaining.removeFirstOrNull() ?: error("ScriptedPromptExecutor has no step left for call ${calls.size}.")
        return step(prompt)
    }

    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> {
        streamingCalls++
        error("ModelPort has no streaming member, so the bridge must never stream.")
    }

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
        error("The bridge never moderates.")

    override fun close() = Unit
}

private val at = Instant.fromEpochSeconds(1_766_000_000)

fun reply(
    vararg parts: MessagePart.ResponsePart,
    finishReason: String? = null,
    inputTokens: Int? = null,
    outputTokens: Int? = null,
    totalTokens: Int? = null,
): suspend (Prompt) -> Message.Assistant = {
    Message.Assistant(
        parts.toList(),
        ResponseMetaInfo(at, totalTokens, inputTokens, outputTokens),
        finishReason,
    )
}

fun fails(error: Exception): suspend (Prompt) -> Message.Assistant = { throw error }
