@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

/** Estimates token count of messages for budgeting and summarization. */
public fun interface TokenEstimator {
    /** Returns the estimated token count of [messages]. */
    public fun estimate(messages: List<Message>): Int

    /** Built-in estimator instances. */
    public companion object {
        /**
         * Built-in approximate token estimator; not a provider tokenizer. Four characters count as one token. A file of a user
         * message is an estimate from its type and size, not from what it shows: 3,000 tokens for an image, 3,000 for each
         * 100 KB of a PDF, and ten a second for audio at a usual bit rate.
         */
        public val Approximate: TokenEstimator = TokenEstimator { messages ->
            val characters = messages.sumOf { it.estimatedCharacters() }
            ((characters + 3) / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

private fun Message.estimatedCharacters(): Long = when (this) {
    is Message.System -> text.length.toLong()
    is Message.User -> text.length.toLong() + parts.sumOf { it.charactersInUserMessage() }
    is Message.Assistant -> text.length.toLong() + toolCalls.sumOf { call ->
        call.id.length.toLong() + call.name.length + call.arguments.toString().length
    } + parts.sumOf { it.toJson().toString().length.toLong() }
    is Message.ToolOutput -> toolCallId.length.toLong() + text.length + parts.sumOf { it.toJson().toString().length.toLong() }
}

/** Only a user message hands its files to the model; a tool's file is a line in the tool's text. */
private fun ContentPart.charactersInUserMessage(): Long {
    val json = toJson().toString().length.toLong()
    if (this !is FileContentPart) return json
    val type = mediaType.lowercase()
    val tokens = when {
        type.startsWith("image/") -> TOKENS_OF_AN_IMAGE
        type.startsWith("application/pdf") -> TOKENS_OF_AN_IMAGE * (bytes / BYTES_OF_A_PDF_PAGE + 1)
        type.startsWith("audio/") && "wav" in type -> bytes / WAV_BYTES_OF_A_TOKEN + 1
        type.startsWith("audio/") -> bytes / MP3_BYTES_OF_A_TOKEN + 1
        else -> return json
    }
    return tokens * CHARACTERS_OF_A_TOKEN
}

private const val CHARACTERS_OF_A_TOKEN = 4L

/** What OpenAI's guide gives for an image of 2048 by 2048 pixels or more: the most one image costs at high detail. */
private const val TOKENS_OF_AN_IMAGE = 3_000L
private const val BYTES_OF_A_PDF_PAGE = 100_000L

/** A tenth of a second: 16-bit mono at 16 kHz, and 128 kbit/s. */
private const val WAV_BYTES_OF_A_TOKEN = 3_200L
private const val MP3_BYTES_OF_A_TOKEN = 1_600L
