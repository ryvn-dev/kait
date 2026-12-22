package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.providerFailure
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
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
    suspend fun mapResponseException(e: ResponseException): Exception {
        val body = try {
            e.response.bodyAsText()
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
        val retryAfter = parseRetryAfterHeader(response.headers.getAll(HttpHeaders.RetryAfter))
        return if (response.status.value == 429 && !isQuotaError(bodyText)) {
            RateLimitException(
                retryAfter = retryAfter,
                message = "Rate limited by provider (HTTP 429) from $messageEndpoint: $summary",
            )
        } else {
            val hint = if (
                response.status.value in listOf(401, 403) &&
                summary.contains("scope", ignoreCase = true)
            ) {
                " The key may not grant $messageEndpoint; check the key permissions " +
                    "for this endpoint or switch the OpenAI API mode."
            } else if (response.status.value in listOf(401, 403)) {
                if (apiKey.isNullOrBlank()) {
                    " The server refused the call and no apiKey was passed; if it needs a key, pass apiKey, " +
                        "for example from OPENAI_API_KEY."
                } else {
                    " The server refused the key: check OPENAI_API_KEY or the apiKey you passed."
                }
            } else if (response.status.value == 429) {
                QUOTA_HINT
            } else {
                ""
            }
            providerFailure(
                statusCode = response.status.value,
                message = "Provider error (HTTP ${response.status.value}) " +
                    "from $messageEndpoint: $summary$hint",
                retryAfter = retryAfter?.takeIf { response.status.value >= 500 },
            )
        }
    }

    fun redact(text: String): String {
        var result = text.replace(endpoint, messageEndpoint)
        val key = apiKey?.takeIf { it.isNotBlank() }
        if (key != null) {
            result = result.replace("Bearer $key", "[redacted]").replace(key, "[redacted]")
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
            else -> return IllegalStateException(message, cause)
        }
        if (cause != null) copy.initCause(cause)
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

    fun malformedField(what: String, body: String): ProviderException = ProviderException(
        null,
        "Provider sent $what (${bodyDescription(body)}). Check that the endpoint speaks the OpenAI " +
            "${if (api == OpenAiApi.Responses) "Responses" else "Chat Completions"} format, then retry.",
    )

    fun malformedContent(body: String): ProviderException = ProviderException(
        null,
        "Provider sent message content that is neither text nor a list of parts with string text " +
            "(${bodyDescription(body)}). Check that the endpoint speaks the OpenAI " +
            "${if (api == OpenAiApi.Responses) "Responses" else "Chat Completions"} format, then retry.",
    )

    fun invalidJson(body: String, cause: Exception? = null): ProviderException =
        ProviderException(
            null,
            "Provider returned invalid JSON (${bodyDescription(body, cause)}). " +
                "Check the provider status and request, then retry.",
            cause?.let { IllegalStateException(bodyDescription(body, it)) },
        )

    fun noOutput(bodyText: String): ProviderException = ProviderException(
        null,
        "Provider response had no output (${bodyDescription(bodyText)}). " +
            "Check the provider status and request, then retry.",
    )
}

private const val OK_STATUS = 200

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
