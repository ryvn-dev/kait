@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

/** Estimates token count of messages for budgeting and summarization. */
public fun interface TokenEstimator {
    /** Returns the estimated token count of [messages]. */
    public fun estimate(messages: List<Message>): Int

    /** Built-in estimator instances. */
    public companion object {
        /** Built-in approximate token estimator; not a provider tokenizer. */
        public val Approximate: TokenEstimator = TokenEstimator { messages ->
            val characters = messages.sumOf { it.estimatedCharacters() }
            ((characters + 3) / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

private fun Message.estimatedCharacters(): Long = when (this) {
    is Message.System -> text.length.toLong()
    is Message.User -> text.length.toLong() + parts.sumOf { it.toJson().toString().length.toLong() }
    is Message.Assistant -> text.length.toLong() + toolCalls.sumOf { call ->
        call.id.length.toLong() + call.name.length + call.arguments.toString().length
    } + parts.sumOf { it.toJson().toString().length.toLong() }
    is Message.ToolOutput -> toolCallId.length.toLong() + text.length + parts.sumOf { it.toJson().toString().length.toLong() }
}
