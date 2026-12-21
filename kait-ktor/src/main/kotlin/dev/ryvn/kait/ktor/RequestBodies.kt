package dev.ryvn.kait.ktor

import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.Buffer
import kotlinx.io.readString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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

/**
 * True when [call] declares a JSON body (`application/json`, with or without parameters); otherwise answers 415
 * `unsupported_media_type` and returns false. A bodiless request needs the header too: a form, a text body or none is
 * what a page on another site can send without asking, so no built-in POST route accepts one.
 */
internal suspend fun requireJsonBody(call: ApplicationCall): Boolean {
    val declared = try {
        call.request.contentType()
    } catch (e: BadContentTypeFormatException) {
        null
    }
    if (declared?.match(ContentType.Application.Json) == true) return true
    call.respondError(
        HttpStatusCode.UnsupportedMediaType,
        errorResponse(
            "unsupported_media_type",
            "Content-Type must be application/json, and nothing was run. Send the request with that header, also when it has no body.",
            retryable = false,
        ),
    )
    return false
}

/** The deepest nesting of objects and arrays the turn routes take in a decision's arguments (KAIT-E142). */
internal const val MAX_ARGUMENT_DEPTH: Int = 64

/** True when objects and arrays in [this] nest deeper than [max]; walked without recursion, so any depth is safe. */
internal fun JsonElement.nestsDeeperThan(max: Int): Boolean {
    val pending = ArrayDeque<Pair<JsonElement, Int>>()
    pending.addLast(this to 1)
    while (pending.isNotEmpty()) {
        val (element, depth) = pending.removeLast()
        val children: Collection<JsonElement> = when (element) {
            is JsonObject -> element.values
            is JsonArray -> element
            else -> continue
        }
        if (depth > max) return true
        for (child in children) pending.addLast(child to depth + 1)
    }
    return false
}
