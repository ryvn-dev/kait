@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.Usage
import dev.ryvn.kait.chargeBudgetScope
import dev.ryvn.kait.checkBudgetScope
import dev.ryvn.kait.retryMiddleware
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

private const val DEFAULT_SUMMARY_PROMPT: String =
    "You compress the earlier part of a conversation between a user and an AI assistant so the " +
        "assistant can continue it. Write a concise summary that keeps the user's goals, decisions " +
        "made, facts and figures established, tool results that still matter, and open questions. " +
        "Reply with the summary only."

private const val SUMMARY_PREFIX: String = "Here is a summary of the conversation to date:\n\n"

/**
 * Compacts history over [triggerTokens] with one call to [model]. That call is outside the agent's
 * model-call chain: [modelCallTimeout] bounds each attempt (null: only the run `timeout` does).
 */
public fun <C> summarizationMiddleware(
    model: ChatModel,
    triggerTokens: Int,
    keepMessages: Int = 20,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    summaryPrompt: String = DEFAULT_SUMMARY_PROMPT,
    retries: Int = 2,
    modelCallTimeout: Duration? = null,
): AgentMiddleware<C> =
    SummarizationMiddleware(model, triggerTokens, keepMessages, estimator, summaryPrompt, retries, modelCallTimeout)

internal class SummarizationMiddleware<C>(
    private val model: ChatModel,
    private val triggerTokens: Int,
    private val keepMessages: Int,
    private val estimator: TokenEstimator,
    private val summaryPrompt: String,
    retries: Int,
    private val modelCallTimeout: Duration?,
) : AgentMiddleware<C> {
    init {
        require(triggerTokens > 0) { "triggerTokens must be positive." }
        require(keepMessages > 0) { "keepMessages must be positive." }
        require(retries >= 0) { "retries must not be negative." }
        require(summaryPrompt.isNotBlank()) { "summaryPrompt must not be blank." }
        require(modelCallTimeout == null || modelCallTimeout.isPositive()) {
            "modelCallTimeout must be positive or null."
        }
    }

    private val retry: AgentMiddleware<C> = retryMiddleware(retries)

    private val stillOverKey = "summarization:" + java.util.UUID.randomUUID()

    override suspend fun beforeModel(state: AgentState, context: C): AgentState {
        val messages = state.messages
        val run = currentCoroutineContext()[KaitRun]
        if (estimator.estimate(messages) < triggerTokens) {
            run?.attributes?.remove(stillOverKey)
            return state
        }
        if (run?.attributes?.containsKey(stillOverKey) == true) return state
        val cut = cutIndex(messages) ?: return state
        val request = ModelRequest(
            model = model,
            messages = listOf(Message.System(summaryPrompt), Message.User(transcript(messages.subList(0, cut)))),
            step = state.step,
        )
        val response = retry.wrapModelCall(request, context) { summarize(it) }
        val summary = response.message.text.trim()
        if (summary.isEmpty()) {
            throw ProviderException(
                statusCode = null,
                message = "The summarization model returned an empty summary. Check the model and " +
                    "summaryPrompt passed to summarizationMiddleware.",
            )
        }
        val summaryUsage = response.usage
            ?: Usage(estimator.estimate(request.messages), estimator.estimate(listOf(response.message)))
        val compacted = listOf(Message.User(SUMMARY_PREFIX + summary)) + messages.subList(cut, messages.size)
        if (estimator.estimate(compacted) >= triggerTokens) run?.attributes?.put(stillOverKey, true)
        return state.copy(messages = compacted, usage = state.usage + summaryUsage)
    }

    private suspend fun summarize(request: ModelRequest): ModelResponse {
        checkBudgetScope()
        val bound = modelCallTimeout
        val response = if (bound == null) {
            request.model.complete(request)
        } else {
            withTimeoutOrNull(bound) { request.model.complete(request) }
                ?: throw KaitTimeoutException(bound, perModelCall = true)
        }
        chargeBudgetScope(
            response.usage
                ?: Usage(estimator.estimate(request.messages), estimator.estimate(listOf(response.message))),
        )
        return response
    }

    private fun cutIndex(messages: List<Message>): Int? =
        (messages.size - keepMessages downTo 1).firstOrNull { messages[it] is Message.User }

    private fun transcript(messages: List<Message>): String = messages.joinToString("\n\n") { message ->
        when (message) {
            is Message.System -> "System: ${message.text}"
            is Message.User -> "User: ${message.text}"
            is Message.Assistant -> buildString {
                append("Assistant: ${message.text}")
                for (call in message.toolCalls) append("\nAssistant called tool ${call.name} with ${call.arguments}")
            }
            is Message.ToolResult -> if (message.isError) {
                "Tool error: ${message.text}"
            } else {
                "Tool result: ${message.text}"
            }
        }
    }
}
