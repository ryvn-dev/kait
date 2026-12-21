@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.ToolCall

@OptIn(ExperimentalKaitApi::class)
internal class LoopTurn : ModelTurn {
    var feedback: String? = null
    var misuse: String? = null
    var closed: Boolean = false

    @ExperimentalKaitApi
    override fun reask(feedback: String): Nothing {
        if (closed) {
            throw KaitConfigurationException(
                "KAIT-E122",
                "reask(feedback) was called after its afterModel hook returned. " +
                    "Call reask(feedback) inside afterModel, while judging the answer.",
            )
        }
        if (feedback.isBlank()) {
            misuse = "reask(feedback) needs the reason the answer was rejected. " +
                "Pass non-blank feedback, for example reask(\"Answer in one sentence.\")."
        } else {
            this.feedback = feedback
        }
        throw Reasked()
    }
}

internal class Reasked : RuntimeException(null, null, false, false)

internal fun blankedAnswer(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "afterModel deleted or blanked the model's answer, so the " +
        "run would succeed with an empty reply. Keep an assistant " +
        "message, rewrite its text, or call reask(feedback) to " +
        "reject the answer explicitly.",
)

internal fun reaskOnStream(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "reask(feedback) was called on a stream, but the " +
        "rejected text was already sent as tokens. Set " +
        "streamOnlyAcceptedText = true in createAgent { } " +
        "so text is sent only after afterModel accepts it, " +
        "or use invoke instead of stream.",
)

internal fun unansweredUserMessage(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "afterModel left a user message after the model's answer; " +
        "it would never be answered. Call reask(feedback) " +
        "inside afterModel to ask the model again.",
)

/** How many messages of [messages] that are not [discarded] come after [message]; none when it is not there. */
internal fun visibleAfter(messages: List<Message>, discarded: List<Message>, message: Message): Int {
    val at = messages.indexOfFirst { it === message }
    if (at < 0) return 0
    return (at + 1 until messages.size).count { index -> discarded.none { it === messages[index] } }
}

/**
 * Where a rejected answer or its feedback goes back into [messages] after beforeModel replaced them: before the
 * [newer] messages that are not [discarded] and came after it, so it never follows evidence newer than itself.
 */
internal fun positionBefore(messages: List<Message>, discarded: List<Message>, newer: Int): Int {
    var position = messages.size
    var seen = 0
    while (position > 0 && seen < newer) {
        position--
        if (discarded.none { it === messages[position] }) seen++
    }
    return position
}

/** The outputs recorded for the tool calls of a rejected answer, which never run. */
internal fun notExecuted(toolCalls: List<ToolCall>): List<Message.ToolOutput> = toolCalls.map { call ->
    Message.ToolOutput(
        call.id,
        "Not executed: the answer was rejected. " +
            "Answer the feedback first.",
        isError = true,
        toolName = call.name,
    )
}
