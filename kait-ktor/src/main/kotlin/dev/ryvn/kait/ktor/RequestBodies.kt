package dev.ryvn.kait.ktor

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.Buffer
import kotlinx.io.readString

internal const val DEFAULT_MAX_REQUEST_BYTES: Long = 1024L * 1024

internal const val DEFAULT_MAX_MESSAGE_CHARS: Int = 100_000

/**
 * The body of [call] as UTF-8 text, or null when it is over [maxBytes]: by its Content-Length, before anything is read,
 * or while it is read, of which at most [maxBytes] + 1 bytes are ever taken, whatever the header says.
 */
internal suspend fun receiveBoundedText(call: ApplicationCall, maxBytes: Long): String? {
    val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > maxBytes) return null
    val buffer = Buffer()
    val read = call.receiveChannel().readRemaining(if (maxBytes == Long.MAX_VALUE) maxBytes else maxBytes + 1).transferTo(buffer)
    if (read > maxBytes) {
        buffer.clear()
        return null
    }
    return buffer.readString()
}

internal fun bodyTooLarge(maxBytes: Long): KaitErrorResponse = errorResponse(
    "payload_too_large",
    "The request body is over the server's limit of $maxBytes bytes, and nothing was run. Send a shorter request.",
    retryable = false,
    code = "KAIT-E141",
)

internal fun messageTooLong(maxChars: Int): KaitErrorResponse = errorResponse(
    "payload_too_large",
    "Field \"message\" is over the server's limit of $maxChars characters, and nothing was run. Send a shorter message.",
    retryable = false,
    code = "KAIT-E141",
)
