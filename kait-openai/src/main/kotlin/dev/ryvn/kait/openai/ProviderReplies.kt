package dev.ryvn.kait.openai

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.charset
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readLineStrictTo
import java.io.ByteArrayOutputStream
import java.io.EOFException

/** The most bytes of one reply that [OpenAiChatModel.complete] reads. */
internal const val MAX_REPLY_BYTES: Long = 32L * 1024 * 1024

/** The most bytes of one event of a stream that [OpenAiChatModel.stream] reads. */
internal const val MAX_STREAM_EVENT_BYTES: Long = 16L * 1024 * 1024

/** The most bytes of an error body that are read for its message; the rest is dropped. */
internal const val MAX_ERROR_BYTES: Long = 1024L * 1024

private const val READ_BYTES = 8 * 1024

/** This body as text, or null when it is longer than [limit] bytes; nothing past the limit is kept in memory. */
internal suspend fun HttpResponse.textWithin(limit: Long): String? {
    val (bytes, more) = bodyAsChannel().readUpTo(limit)
    return if (more) null else String(bytes, charset() ?: Charsets.UTF_8)
}

/** The first [limit] bytes of this body as text. */
internal suspend fun HttpResponse.textUpTo(limit: Long): String =
    String(bodyAsChannel().readUpTo(limit).first, charset() ?: Charsets.UTF_8)

/** The first [limit] bytes, and whether there were more. */
private suspend fun ByteReadChannel.readUpTo(limit: Long): Pair<ByteArray, Boolean> {
    val kept = ByteArrayOutputStream()
    val chunk = ByteArray(READ_BYTES)
    while (true) {
        val read = readAvailable(chunk, 0, chunk.size)
        if (read < 0) break
        val room = limit - kept.size()
        if (read > room) {
            kept.write(chunk, 0, room.toInt())
            return kept.toByteArray() to true
        }
        kept.write(chunk, 0, read)
    }
    closedCause?.let { throw it }
    return kept.toByteArray() to false
}

/**
 * The next line of an event stream, or null at its end. The last line may lack its line break; a connection that
 * was cut throws its cause, and a line over [limit] bytes throws Ktor's TooLongLineException.
 */
internal suspend fun ByteReadChannel.readEventLine(limit: Long): String? {
    val line = StringBuilder()
    return try {
        if (readLineStrictTo(line, limit) >= 0) line.toString() else null
    } catch (e: EOFException) {
        if (closedCause != null) throw e
        line.toString()
    }
}

private val OPAQUE_ID = Regex("[A-Za-z0-9._:-]{1,128}")

/** The provider's own id of this call from `x-request-id`, for its support and the logs, or null without a plain one. */
internal fun HttpResponse.providerRequestId(): String? = headers["x-request-id"]?.takeIf { OPAQUE_ID.matches(it) }

/** The provider's `x-should-retry` answer for a refused call, as the official OpenAI clients read it; null for any other value. */
internal fun HttpResponse.shouldRetry(): Boolean? = headers["x-should-retry"]?.toBooleanStrictOrNull()
