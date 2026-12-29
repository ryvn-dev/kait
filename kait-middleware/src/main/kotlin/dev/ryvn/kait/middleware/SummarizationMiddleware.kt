@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.Usage
import kotlinx.coroutines.currentCoroutineContext
import org.slf4j.LoggerFactory

private const val DEFAULT_SUMMARY_PROMPT: String =
    "You compress the earlier part of a conversation between a user and an AI assistant so the " +
        "assistant can continue it. Write a concise summary that keeps the user's goals, decisions " +
        "made, facts and figures established, tool results that still matter, and open questions. " +
        "Reply with the summary only."

private const val SUMMARY_PREFIX: String = "Here is a summary of the conversation to date:\n\n"

// Not Unknown: a compatible server may send no finish reason with a whole reply.
private val cutShort = setOf(FinishReason.Length, FinishReason.ContentFilter)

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
 * only added to the returned state. The summary request carries at most [triggerTokens] estimated tokens of history: when
 * the messages to replace hold more, the oldest are left out, an earlier summary last, and one WARN line says how many;
 * the overload with `maxSummaryInputTokens` sets another bound. A [triggerTokens] or [keepMessages] of 0 or less, or a blank
 * [summaryPrompt], throws IllegalArgumentException; an empty summary, or one whose finish reason is `Length` or
 * `ContentFilter`, throws `ProviderException` (KAIT-E301) and replaces nothing. Only these two finish reasons are refused:
 * a summary with `Unknown` is used. The files of a message that is replaced are named to [model] by name, type and size, not
 * sent: what they show is in the summary only when the conversation said it, and later calls no longer carry them.
 */
public fun <C> summarizationMiddleware(
    model: ChatModel,
    triggerTokens: Int,
    keepMessages: Int = 20,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    summaryPrompt: String = DEFAULT_SUMMARY_PROMPT,
): AgentMiddleware<C> =
    SummarizationMiddleware(model, triggerTokens, keepMessages, estimator, summaryPrompt, maxInputTokens = triggerTokens)

/**
 * Experimental: [summarizationMiddleware] whose summary request carries at most [maxSummaryInputTokens] estimated tokens
 * of history, for a summary [model] with a smaller context window than the agent's; 0 or less throws
 * IllegalArgumentException.
 */
@ExperimentalKaitApi
public fun <C> summarizationMiddleware(
    model: ChatModel,
    triggerTokens: Int,
    keepMessages: Int = 20,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    summaryPrompt: String = DEFAULT_SUMMARY_PROMPT,
    maxSummaryInputTokens: Int,
): AgentMiddleware<C> =
    SummarizationMiddleware(model, triggerTokens, keepMessages, estimator, summaryPrompt, maxSummaryInputTokens)

private val log = LoggerFactory.getLogger(SummarizationMiddleware::class.java)

internal class SummarizationMiddleware<C>(
    private val model: ChatModel,
    private val triggerTokens: Int,
    private val keepMessages: Int,
    private val estimator: TokenEstimator,
    private val summaryPrompt: String,
    private val maxInputTokens: Int,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

    init {
        require(triggerTokens > 0) { "triggerTokens must be positive." }
        require(keepMessages > 0) { "keepMessages must be positive." }
        require(summaryPrompt.isNotBlank()) { "summaryPrompt must not be blank." }
        require(maxInputTokens > 0) { "maxSummaryInputTokens must be positive." }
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
            messages = listOf(Message.System(summaryPrompt), Message.User(transcript(messages.subList(0, cut), run?.runId))),
        )
            .withStep(state.step)
        val response = run?.callModel(request) ?: model.complete(request)
        val ofRun = run?.let { " for run '${it.runId}'" }.orEmpty()
        if (response.finishReason in cutShort) {
            throw ProviderException(
                statusCode = null,
                message = "The model passed to summarizationMiddleware did not finish its summary$ofRun (finishReason = " +
                    "${response.finishReason}), so the history was not replaced. Raise that model's output limit, lower " +
                    "maxSummaryInputTokens, or pass another model.",
            )
        }
        val summary = response.message.text.trim()
        if (summary.isEmpty()) {
            throw ProviderException(
                statusCode = null,
                message = "The model passed to summarizationMiddleware returned an empty summary$ofRun, so the history was not " +
                    "replaced. Check that model and summaryPrompt.",
            )
        }
        val compacted = listOf(Message.User(SUMMARY_PREFIX + summary)) + messages.subList(cut, messages.size)
        if (estimator.estimate(compacted) >= triggerTokens) run?.attributes?.put(stillOverKey, true)
        if (run != null) return state.withMessages(compacted)
        return state.withMessages(compacted).withUsage(state.usage + (response.usage ?: Usage()))
    }

    private fun cutIndex(messages: List<Message>): Int? =
        (messages.size - keepMessages downTo 1).firstOrNull { messages[it] is Message.User }

    /** [messages] as text of at most [maxInputTokens]: the newest that fit, after an earlier summary when there is one. */
    private fun transcript(messages: List<Message>, runId: String?): String {
        val entries = messages.map(::entry)
        val tokens = entries.map(::tokensOf)
        if (tokens.sumOf { it.toLong() } <= maxInputTokens) return entries.joinToString("\n\n")
        // An earlier summary stands for everything before it, so it stays unless it alone takes half the room.
        val summarized = (messages.first() as? Message.User)?.text?.startsWith(SUMMARY_PREFIX) == true && tokens.first() <= maxInputTokens / 2
        val oldest = if (summarized) 1 else 0
        var left = maxInputTokens - if (summarized) tokens.first() else 0
        var from = entries.size
        while (from > oldest && tokens[from - 1] <= left) left -= tokens[--from]
        val newest = if (from < entries.size) entries.subList(from, entries.size) else listOf(cutToFit(entries[--from], left))
        val leftOut = from - oldest
        log.atWarn()
            .addKeyValue("runId", runId)
            .addKeyValue("messages", entries.size)
            .addKeyValue("leftOut", leftOut)
            .addKeyValue("maxInputTokens", maxInputTokens)
            .log("The history to summarize was over the input bound; the oldest messages are not in the summary")
        val note = if (leftOut > 0) listOf("[$leftOut earlier messages left out]") else emptyList()
        return (entries.take(oldest) + note + newest).joinToString("\n\n")
    }

    private fun tokensOf(text: String): Int = estimator.estimate(listOf(Message.User(text)))

    /** The start of [text] that [tokens] hold, marked as cut. */
    private fun cutToFit(text: String, tokens: Int): String {
        var kept = text
        var size = tokensOf(kept)
        while (size > tokens && kept.length > 1) {
            kept = kept.take((kept.length.toLong() * tokens / size).toInt().coerceIn(1, kept.length - 1))
            size = tokensOf(kept)
        }
        return kept.dropLastWhile { it.isHighSurrogate() } + " [cut]"
    }

    private fun entry(message: Message): String = when (message) {
        is Message.System -> "System: ${message.text}"
        is Message.User -> buildString {
            append("User: ${message.text}")
            for (part in message.parts) if (part is FileContentPart) append("\n${fileLine(part)}")
        }
        is Message.Assistant -> buildString {
            append("Assistant: ${message.text}")
            for (call in message.toolCalls) append("\nAssistant called tool ${call.name} with ${call.arguments}")
        }
        is Message.ToolOutput -> if (message.isError) "Tool error: ${message.text}" else "Tool result: ${message.text}"
    }
}

/** The line a tool's file has in its text. */
private fun fileLine(file: FileContentPart): String =
    "[file${file.name?.let { " $it" }.orEmpty()}, ${file.mediaType}, ${file.bytes} bytes]"
