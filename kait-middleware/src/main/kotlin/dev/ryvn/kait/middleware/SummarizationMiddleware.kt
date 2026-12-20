@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.Usage
import kotlinx.coroutines.currentCoroutineContext

private const val DEFAULT_SUMMARY_PROMPT: String =
    "You compress the earlier part of a conversation between a user and an AI assistant so the " +
        "assistant can continue it. Write a concise summary that keeps the user's goals, decisions " +
        "made, facts and figures established, tool results that still matter, and open questions. " +
        "Reply with the summary only."

private const val SUMMARY_PREFIX: String = "Here is a summary of the conversation to date:\n\n"

/**
 * Compacts history before a model call once [estimator] (default `TokenEstimator.Approximate`) puts it at
 * [triggerTokens] or more: the messages before the last [keepMessages] (default 20), cut at a user message, are
 * replaced with one summary written by [model] from [summaryPrompt] (default: keep the user's goals, decisions,
 * facts, tool results that still matter, and open questions). The summary is one `Message.User` that starts with
 * "Here is a summary of the conversation to date:", and the checkpointer saves it in place of the messages it replaced,
 * so later turns load it as history. Inside a run the summary call is made through the
 * experimental [KaitRun.callModel], so the run's usage, withBudget, provider attempts, modelCallTimeout and retries
 * apply to it, and wrapModelCall middleware does not see it; the middleware itself is stable and needs no opt-in.
 * Outside a run (no [KaitRun] in the coroutine context, as when code calls `beforeModel` itself) it calls [model]
 * directly and unmetered: no budget, provider attempt limit, timeout or retry applies, and the summary's usage is
 * only added to the returned state. A [triggerTokens] or [keepMessages] of 0 or less, or a blank
 * [summaryPrompt], throws IllegalArgumentException; an empty summary throws `ProviderException` (KAIT-E301).
 */
public fun <C> summarizationMiddleware(
    model: ChatModel,
    triggerTokens: Int,
    keepMessages: Int = 20,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    summaryPrompt: String = DEFAULT_SUMMARY_PROMPT,
): AgentMiddleware<C> =
    SummarizationMiddleware(model, triggerTokens, keepMessages, estimator, summaryPrompt)

internal class SummarizationMiddleware<C>(
    private val model: ChatModel,
    private val triggerTokens: Int,
    private val keepMessages: Int,
    private val estimator: TokenEstimator,
    private val summaryPrompt: String,
) : AgentMiddleware<C> {
    init {
        require(triggerTokens > 0) { "triggerTokens must be positive." }
        require(keepMessages > 0) { "keepMessages must be positive." }
        require(summaryPrompt.isNotBlank()) { "summaryPrompt must not be blank." }
    }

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
        )
            .withStep(state.step)
        val response = run?.callModel(request) ?: model.complete(request)
        val summary = response.message.text.trim()
        if (summary.isEmpty()) {
            throw ProviderException(
                statusCode = null,
                message = "The summarization model returned an empty summary. Check the model and " +
                    "summaryPrompt passed to summarizationMiddleware.",
            )
        }
        val compacted = listOf(Message.User(SUMMARY_PREFIX + summary)) + messages.subList(cut, messages.size)
        if (estimator.estimate(compacted) >= triggerTokens) run?.attributes?.put(stillOverKey, true)
        if (run != null) return state.withMessages(compacted)
        return state.withMessages(compacted).withUsage(state.usage + (response.usage ?: Usage()))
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
            is Message.ToolOutput -> if (message.isError) {
                "Tool error: ${message.text}"
            } else {
                "Tool result: ${message.text}"
            }
        }
    }
}
