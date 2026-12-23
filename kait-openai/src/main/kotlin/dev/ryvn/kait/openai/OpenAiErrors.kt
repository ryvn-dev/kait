package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.providerFailure
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * The exceptions for failed calls and unreadable replies. Holds [apiKey] and the full [endpoint] to keep both out
 * of error text; messages name [messageEndpoint].
 */
internal class OpenAiErrors(
    private val apiKey: String?,
    private val api: OpenAiApi,
    private val endpoint: String,
    private val messageEndpoint: String,
) {
    private val checkFormat = "Check that the endpoint speaks the OpenAI " +
        "${if (api == OpenAiApi.Responses) "Responses" else "Chat Completions"} format, then retry."

    suspend fun mapResponseException(e: ResponseException): Exception {
        val body = try {
            e.response.textUpTo(MAX_ERROR_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unreadable: Exception) {
            ""
        }
        return mapError(e.response, body)
    }

    @OptIn(ExperimentalKaitApi::class)
    fun mapError(response: HttpResponse, bodyText: String): Exception {
        val summary = summarizeError(bodyText)
        val status = response.status.value
        val retryAfter = requestedWait(response.headers.getAll(RETRY_AFTER_MS), response.headers.getAll(HttpHeaders.RetryAfter))
        val requestId = response.providerRequestId()
        val shouldRetry = response.shouldRetry()
        val source = messageEndpoint + requestId?.let { " (request id $it)" }.orEmpty()
        val exhausted = status == 429 && isQuotaError(bodyText)
        return if (status == 429 && !exhausted && shouldRetry != false) {
            RateLimitException(
                retryAfter = retryAfter,
                message = "Rate limited by provider (HTTP 429) from $source: ${summary.trimEnd('.')}. " +
                    "Send fewer requests, or raise the limit with the provider.",
            )
        } else {
            val hint = if (
                status in listOf(401, 403) &&
                summary.contains("scope", ignoreCase = true)
            ) {
                " The key may not grant $messageEndpoint; check the key permissions " +
                    "for this endpoint or switch the OpenAI API mode."
            } else if (status in listOf(401, 403)) {
                if (apiKey == null) {
                    " The server refused the call and no apiKey was passed; if it needs a key, pass one, for example " +
                        "apiKey = ApiKey.fromEnv(\"$OPENAI_API_KEY\"): that variable is read by default for OpenAI's own host only."
                } else {
                    " The server refused the key: check OPENAI_API_KEY or the apiKey you passed."
                }
            } else if (exhausted) {
                QUOTA_HINT
            } else if (status == 429) {
                " The provider said not to retry this rate limit: send fewer requests, or raise the limit with the provider."
            } else {
                nextStep(status, shouldRetry)
            }
            providerFailure(
                statusCode = status,
                message = "Provider error (HTTP $status) from $source: ${if (hint.isEmpty()) summary else summary.asSentence()}$hint",
                retryAfter = retryAfter?.takeIf { shouldRetry == true || !exhausted && (status >= 500 || status == 408 || status == 409 || status == 429) },
                shouldRetry = shouldRetry,
                requestId = requestId,
            )
        }
    }

    /**
     * What to do about a refusal with [status], read from it and the provider's [shouldRetry] alone. A 400 must not name
     * the native response format here: [OpenAiChatModel.complete] looks for it in the message to drop the native schema.
     */
    private fun nextStep(status: Int, shouldRetry: Boolean?): String = when {
        status == 400 -> " The provider refused the request as it was sent. Unless its text above names the cause, check in " +
            "this order: the model name, a parameter that this model or endpoint does not accept (reasoningEffort, " +
            "extraBody), a conversation longer than the model's context window, and the schemas of the tools and of the " +
            "output type."
        status == 404 -> " The provider has no such endpoint or no such model, and the status alone does not say which. " +
            "Check that baseUrl is the API root, to which Kait adds ${api.path}, then the model name (on some hosts a " +
            "deployment name), and whether the model or host needs api = OpenAiApi." +
            "${OpenAiApi.entries.first { it != api }}."
        status >= 500 -> " The provider failed to handle the request.${laterStep(shouldRetry)}"
        status == 408 || status == 409 -> laterStep(shouldRetry)
        else -> ""
    }

    private fun laterStep(shouldRetry: Boolean?): String =
        (if (shouldRetry == false) " The provider said not to retry this now, so a Kait agent does not." else AGENT_RETRIES) +
            " Send the request again later; a turn from start keeps its state, so resume it."

    /** A call that got no response, or whose response [requestId] names broke off. */
    @OptIn(ExperimentalKaitApi::class)
    fun unreachable(e: Exception, requestId: String?): ProviderException = providerFailure(
        statusCode = null,
        message = "Could not reach provider at $messageEndpoint: ${redact(e.message ?: "no detail").trimEnd('.')}. " +
            "Check the network and baseUrl, and that the server runs.",
        retryAfter = null,
        cause = sanitizedCause(e),
        requestId = requestId,
    )

    fun redact(text: String): String {
        var result = text.replace(endpoint, messageEndpoint)
        if (apiKey != null) {
            result = result.replace("Bearer $apiKey", "[redacted]").replace(apiKey, "[redacted]")
        }
        result = result.replace(
            Regex("""([A-Za-z][A-Za-z0-9+.-]*://)[^/\s@]*@"""),
            "$1",
        )
        result = result.replace(
            Regex("""([A-Za-z][A-Za-z0-9+.-]*://[^\s?#]*)\?[^\s#]*"""),
            "$1",
        )
        return result
    }

    fun sanitizedCause(e: Exception): Throwable {
        fun rebuild(current: Throwable): Throwable {
            val cause = current.cause?.let { rebuild(it) }
            val message = current.message
            val redacted = message?.let { redact(it) }
            return if (redacted == message && cause === current.cause) {
                current
            } else {
                sameKind(current, "${current.javaClass.simpleName}: ${redacted ?: "no message"}", cause)
            }
        }
        return rebuild(e)
    }

    // The retry tells a failure it must not repeat by type, so a redacted copy keeps the type that decides it.
    private fun sameKind(current: Throwable, message: String, cause: Throwable?): Throwable {
        val copy = when (current) {
            is SocketTimeoutException -> SocketTimeoutException(message)
            is InterruptedIOException -> InterruptedIOException(message)
            is ProtocolException -> ProtocolException(message)
            is SSLPeerUnverifiedException -> SSLPeerUnverifiedException(message)
            is SSLHandshakeException -> SSLHandshakeException(message)
            is CertificateException -> CertificateException(message)
            else -> IllegalStateException(message)
        }
        if (cause != null) copy.initCause(cause)
        copy.stackTrace = current.stackTrace
        return copy
    }

    /** Whether an error body names an exhausted quota: an HTTP 429 that retrying cannot fix. */
    private fun isQuotaError(bodyText: String): Boolean {
        val error = runCatching { json.parseToJsonElement(bodyText) }.getOrNull().objectOrNull()?.get("error").objectOrNull()
        return error?.get("code").stringOrNull() in QUOTA_ERRORS || error?.get("type").stringOrNull() in QUOTA_ERRORS
    }

    private fun summarizeError(bodyText: String): String {
        val parsed = runCatching { json.parseToJsonElement(bodyText) }.getOrNull().objectOrNull()
        val error = parsed?.get("error")
        val message = error.objectOrNull()?.get("message").stringOrNull()
            ?: error.stringOrNull()
        return if (message == null) bodyDescription(bodyText) else redact(message.take(300))
    }

    /**
     * Maps an error object sent inside a successful response or stream. A numeric `code` is read as an HTTP status; a
     * quota code or type is a [ProviderException] that is not retried, with that status or 200; otherwise a
     * rate-limit code or type is [RateLimitException]; a transient string code or type, or none at all, keeps
     * [ProviderException.statusCode] null (retryable); any other string code, such as `invalid_api_key` or
     * `context_length_exceeded`, or a request, auth or quota type, is deterministic and carries the HTTP status 200 of
     * the response that delivered it, so it is not retried.
     */
    fun providerError(error: JsonElement): KaitException {
        val errorObject = error.objectOrNull()
        val message = errorObject?.get("message").stringOrNull()
            ?: error.stringOrNull()
            ?: "provider error object (${bodyDescription(error.toString())})"
        val code = errorObject?.get("code").stringOrNull()?.takeUnless { it.isBlank() }
        val type = errorObject?.get("type").stringOrNull()?.takeUnless { it.isBlank() || it == "error" }
        val numericStatus = code?.toIntOrNull()
        val detail = "Provider sent an error from $messageEndpoint: ${redact(message.take(300))}."
        if (code in QUOTA_ERRORS || type in QUOTA_ERRORS) {
            return ProviderException(numericStatus ?: OK_STATUS, "$detail$QUOTA_HINT")
        }
        if (numericStatus == 429 || code in RATE_LIMIT_ERRORS || type in RATE_LIMIT_ERRORS) {
            return RateLimitException(retryAfter = null, message = "$detail Retry later.")
        }
        val deterministic = when {
            numericStatus != null -> false
            code != null -> code !in TRANSIENT_ERRORS
            else -> type in DETERMINISTIC_ERROR_TYPES
        }
        return when {
            numericStatus != null -> ProviderException(numericStatus, "$detail Check the provider status and request, then retry.")
            deterministic -> ProviderException(
                OK_STATUS,
                "$detail Fix the request, key or model first: sending it again fails the same way.",
            )
            else -> ProviderException(null, "$detail Check the provider status, then retry.")
        }
    }

    fun bodyDescription(body: String, cause: Exception? = null): String {
        val offset = cause?.message?.let {
            Regex("""(?:offset|position) (\d+)""").find(it)?.groupValues?.get(1)
        }
        return "body length ${body.length} chars" +
            (offset?.let { ", parse offset $it" } ?: "")
    }

    fun malformedField(what: String, body: String): ProviderException =
        wrongFormat("Provider sent $what from $messageEndpoint (${bodyDescription(body)}). $checkFormat", body)

    fun malformedContent(body: String): ProviderException = wrongFormat(
        "Provider sent message content that is neither text nor a list of parts with string text from $messageEndpoint " +
            "(${bodyDescription(body)}). $checkFormat",
        body,
    )

    fun invalidJson(body: String, cause: Exception? = null): ProviderException =
        wrongFormat("Provider returned invalid JSON from $messageEndpoint (${bodyDescription(body, cause)}). $checkFormat", body, cause)

    /** A provider that sent more than [limit] bytes as [what], such as "a reply", so the rest was not read. */
    fun tooLarge(what: String, limit: Long): ProviderException {
        val size = "$what of more than ${limit / (1024 * 1024)} MiB"
        return ProviderException(
            null,
            "Provider sent $size from $messageEndpoint, so the rest was not read. Check that baseUrl points at the " +
                "model API, or lower the output limit of the request.",
            ProtocolException(size),
        )
    }

    // The ProtocolException tells the retry that the same request gets the same unreadable reply.
    private fun wrongFormat(message: String, body: String, cause: Exception? = null): ProviderException =
        ProviderException(null, message, ProtocolException(bodyDescription(body, cause)))

    fun malformedChunk(data: String, cause: Exception?): ProviderException = ProviderException(
        null,
        "Provider sent a malformed streaming chunk from $messageEndpoint (${bodyDescription(data, cause)}). " +
            "Check the provider status and request, then retry.",
    )

    /** A stream that ended before [terminal], the event that ends a whole one. */
    fun cutStream(terminal: String): ProviderException = ProviderException(
        null,
        "Provider stream from $messageEndpoint ended before $terminal was received, so the reply may be incomplete. " +
            "Retry the request; if it repeats, check the provider connection.",
    )

    fun noOutput(bodyText: String): ProviderException = ProviderException(
        null,
        "Provider response from $messageEndpoint had no output (${bodyDescription(bodyText)}). " +
            "Check the provider status and request, then retry.",
    )
}

/** This failure with [requestId], the id of the response it came with, unless it has one or there is none. */
@OptIn(ExperimentalKaitApi::class)
internal fun ProviderException.withRequestId(requestId: String?): ProviderException {
    if (requestId == null || this.requestId != null) return this
    val named = providerFailure(statusCode, message.orEmpty(), retryAfter, cause, shouldRetry, requestId)
    named.stackTrace = stackTrace
    return named
}

/** What Kait adds to `baseUrl` to call this API. */
internal val OpenAiApi.path: String
    get() = when (this) {
        OpenAiApi.ChatCompletions -> "/chat/completions"
        OpenAiApi.Responses -> "/responses"
    }

private fun String.asSentence(): String =
    trimEnd().let { if (it.isEmpty() || it.last() in ".!?") it else "$it." }

private const val OK_STATUS = 200

private const val AGENT_RETRIES = " A Kait agent retries this status up to maxRetries times before it throws, with each " +
    "earlier attempt as a suppressed exception; a direct model call is not retried."

private const val RETRY_AFTER_MS = "retry-after-ms"

/** Error codes and types that mean the account is out of quota or credit, which retrying cannot fix. */
private val QUOTA_ERRORS = setOf("insufficient_quota")

private const val QUOTA_HINT = " The account is out of quota: add credit or raise the quota first; sending it again fails " +
    "the same way."

/** Error codes and types that mean the provider rate-limited the call. */
private val RATE_LIMIT_ERRORS = setOf("rate_limit_exceeded", "rate_limit_error", "requests", "tokens")

/** String error codes and types that mean a provider-side, transient failure worth retrying. */
private val TRANSIENT_ERRORS = setOf(
    "server_error", "internal_error", "internal_server_error", "api_error", "service_unavailable", "overloaded",
    "overloaded_error", "slow_down", "timeout", "vector_store_timeout",
)

/** Error types without a code that mean the request itself, the key or the account is wrong. */
private val DETERMINISTIC_ERROR_TYPES = setOf(
    "invalid_request_error", "authentication_error", "permission_error", "not_found_error", "insufficient_quota",
    "invalid_prompt",
)
