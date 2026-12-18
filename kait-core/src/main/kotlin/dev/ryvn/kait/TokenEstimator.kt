package dev.ryvn.kait

public fun interface TokenEstimator {
    public fun estimate(messages: List<Message>): Int

    public companion object {
        public val Approximate: TokenEstimator = TokenEstimator { messages ->
            val characters = messages.sumOf { it.estimatedCharacters() }
            ((characters + 3) / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

private fun Message.estimatedCharacters(): Long = when (this) {
    is Message.System -> text.length.toLong()
    is Message.User -> text.length.toLong()
    is Message.Assistant -> text.length.toLong() + toolCalls.sumOf { call ->
        call.id.length.toLong() + call.name.length + call.arguments.toString().length
    }
    is Message.ToolResult -> toolCallId.length.toLong() + text.length
}
