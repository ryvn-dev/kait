@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import dev.ryvn.kait.providerFailure
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration.Companion.seconds

/** Which OpenAI HTTP API an [OpenAiChatModel] speaks. Chat Completions suits OpenAI-compatible endpoints. */
public enum class OpenAiApi {
    /** Chat Completions API (`/chat/completions`); suits OpenAI-compatible endpoints. */
    ChatCompletions,
    /** Responses API (`/responses`); for keys that grant only that endpoint. */
    Responses,
}

/**
 * Connects an agent to an OpenAI model, or to a server that speaks the same API, such as Ollama: pass the result as
 * `model` in `createAgent { }`. Defaults: [baseUrl] `https://api.openai.com/v1`, the API root to which Kait appends
 * the endpoint path; [api] [OpenAiApi.ChatCompletions]; no [reasoningEffort]; [structuredOutputStrict] true; no
 * [extraBody]; and an HTTP client Kait creates, with no request timeout of its own.
 *
 * A null or blank [apiKey] sends no Authorization header, and throws KaitConfigurationException (KAIT-E225) for OpenAI's own host, `api.openai.com`,
 * which needs a key. With a key, a plain `http` [baseUrl] to a host other than this machine throws
 * KaitConfigurationException (KAIT-E224), since the key would go unencrypted. [configureClient] applies only when
 * [httpClient] is null. Each top-level [extraBody] field
 * replaces the whole field Kait sets by default, never merging into it: `temperature`, `tool_choice`,
 * `reasoning_effort` or `reasoning`, `store`, and on a stream `stream_options`, whose `include_usage` is how streamed
 * usage reaches budgets. `model`, `stream` and `messages` or `input` are always Kait's; `instructions`, `tools` and the
 * structured-output format (`response_format`, or the whole `text` object on Responses) are Kait's whenever the request
 * has them, and an [extraBody] value goes through otherwise. Some reasoning models need reasoningEffort = "none" for
 * tool calling. Returns the [OpenAiChatModel], so a caller that passed no [httpClient] can [OpenAiChatModel.close] the
 * client it created.
 */
public fun openAi(
    model: String,
    apiKey: String? = null,
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: String? = null,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    apiKey = apiKey,
    model = model,
    baseUrl = baseUrl,
    api = api,
    reasoningEffort = reasoningEffort,
    structuredOutputStrict = structuredOutputStrict,
    extraBody = extraBody,
    httpClient = httpClient,
    configureClient = configureClient,
)

/**
 * Experimental: [openAi] with the explicit opt-in [allowKeyOverHttp]. With `true`, an [apiKey] goes over a plain
 * `http` [baseUrl] to any host instead of failing with KAIT-E224: anyone on the network path can read it, so use it
 * only on a network you trust, such as a private gateway without TLS. With `false` it is the [openAi] without it.
 */
@ExperimentalKaitApi
public fun openAi(
    model: String,
    apiKey: String? = null,
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: String? = null,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    allowKeyOverHttp: Boolean,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    apiKey, model, baseUrl, api, reasoningEffort, structuredOutputStrict, extraBody, httpClient, configureClient,
    allowKeyOverHttp,
)

/**
 * Experimental: [openAi] with a typed [reasoningEffort], such as `ReasoningEffort.Low`, so the values are listed in
 * one place; it sends [ReasoningEffort.value], the same request the `String` form sends. [allowKeyOverHttp] is the
 * opt-in of the overload that takes it.
 */
@ExperimentalKaitApi
public fun openAi(
    model: String,
    apiKey: String? = null,
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: ReasoningEffort,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    allowKeyOverHttp: Boolean = false,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    apiKey, model, baseUrl, api, reasoningEffort.value, structuredOutputStrict, extraBody, httpClient,
    configureClient, allowKeyOverHttp,
)

/**
 * OpenAI [ChatModel] that [openAi] returns, for OpenAI and OpenAI-compatible endpoints; Kotlin names spell the
 * provider `OpenAi`. [api] is which OpenAI HTTP API it speaks, and [providerKind] is always `openai`. The other
 * settings (key, model name, base URL, reasoning effort, strictness, extra body) are constructor arguments, not
 * properties, so the API key can never be read back from the instance. As [openAi], it refuses a missing key for
 * `api.openai.com` (KAIT-E225) and an API key over plain `http` to another host (KAIT-E224). One instance may serve concurrent calls; call [close] once in-flight calls
 * finish.
 */
public class OpenAiChatModel internal constructor(
    private val apiKey: String?,
    private val model: String,
    baseUrl: String,
    /** Which OpenAI HTTP API this model speaks; defaults to [OpenAiApi.ChatCompletions]. */
    public val api: OpenAiApi,
    private val reasoningEffort: String?,
    private val structuredOutputStrict: Boolean,
    private val extraBody: JsonObject,
    httpClient: HttpClient?,
    configureClient: HttpClientConfig<*>.() -> Unit,
    allowKeyOverHttp: Boolean,
) : ChatModel {

    /** The model at [baseUrl] with [apiKey] and the other settings as in [openAi]. */
    public constructor(
        apiKey: String?,
        model: String,
        baseUrl: String = "https://api.openai.com/v1",
        api: OpenAiApi = OpenAiApi.ChatCompletions,
        reasoningEffort: String? = null,
        structuredOutputStrict: Boolean = true,
        extraBody: JsonObject = JsonObject(emptyMap()),
        httpClient: HttpClient? = null,
        configureClient: HttpClientConfig<*>.() -> Unit = {},
    ) : this(
        apiKey, model, baseUrl, api, reasoningEffort, structuredOutputStrict, extraBody, httpClient, configureClient,
        allowKeyOverHttp = false,
    )

    init {
        requireKeyForOpenAi(apiKey, baseUrl)
        requireKeySentOverTls(apiKey, baseUrl, allowKeyOverHttp)
    }

    /** Provider kind reported in the agent manifest; always `openai`. */
    override val providerKind: String = "openai"

    private val endpoint: String = baseUrl.trimEnd('/') + when (api) {
        OpenAiApi.ChatCompletions -> "/chat/completions"
        OpenAiApi.Responses -> "/responses"
    }
    private val messageEndpoint: String = endpoint
        .substringBefore('?')
        .substringBefore('#')
        .replace(Regex("""^([A-Za-z][A-Za-z0-9+.-]*://)[^/]*@"""), "$1")
        .replace(Regex("""^(//)[^/]*@"""), "$1")
    private val ownsClient: Boolean = httpClient == null
    private val client: HttpClient = httpClient ?: HttpClient(CIO) {
        expectSuccess = false
        engine {
            requestTimeout = 0
            endpoint {
                connectTimeout = 10_000
                socketTimeout = Long.MAX_VALUE
            }
        }
        configureClient()
    }

    /** Runs one non-streaming completion; a 400 that rejects the native response schema is retried once with the prompt schema only. Throws [RateLimitException] (KAIT-E302) on HTTP 429 and [ProviderException] (KAIT-E301) on an HTTP 429 for an exhausted quota (`insufficient_quota`, not retried) and on other provider or network failures, an unsendable content part fails before any HTTP call (KAIT-E212), and cancellation propagates unwrapped. */
    override suspend fun complete(request: ModelRequest): ModelResponse {
        try {
            return completeOnce(request)
        } catch (e: ProviderException) {
            if (!shouldFallbackToPromptSchema(request, e)) throw e
            log.atDebug()
                .addKeyValue("status", e.statusCode)
                .addKeyValue("api", api)
                .addKeyValue("model", model)
                .log("Retrying a structured output request without the native response schema")
            return completeOnce(
                request.withResponseSchema(null, null),
            )
        }
    }

    private fun shouldFallbackToPromptSchema(
        request: ModelRequest,
        error: ProviderException,
    ): Boolean {
        if (request.responseSchema == null || error.statusCode != 400) return false
        val message = error.message ?: return false
        return listOf("response_format", "json_schema", "text.format", "structured output")
            .any { message.contains(it, ignoreCase = true) }
    }

    private suspend fun completeOnce(request: ModelRequest): ModelResponse {
        try {
            val response = client.post(endpoint) {
                authorize()
                contentType(ContentType.Application.Json)
                setBody(requestBody(request, stream = false).toString())
            }
            val bodyText = response.bodyAsText()
            if (!response.status.isSuccess()) throw mapError(response, bodyText)
            return if (api == OpenAiApi.Responses) {
                parseResponses(bodyText)
            } else {
                parseCompletion(bodyText)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KaitException) {
            throw e
        } catch (e: ResponseException) {
            throw mapResponseException(e)
        } catch (e: Exception) {
            throw ProviderException(
                null,
                "Could not reach provider at $messageEndpoint: ${redact(e.message ?: "")}",
                sanitizedCause(e),
            )
        }
    }

    /** Cold flow streaming one completion per collection; provider failures throw from the flow ([ProviderException] KAIT-E301, [RateLimitException] KAIT-E302, KAIT-E212 for unsendable content parts), cancelling collection cancels the HTTP call, and collector exceptions propagate as-is. Unlike [complete], a 400 that rejects the native response schema is not retried with the prompt schema: it throws [ProviderException]. */
    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        var downstreamFailure: Throwable? = null
        suspend fun emitDownstream(chunk: ModelChunk) {
            try {
                emit(chunk)
            } catch (e: Throwable) {
                downstreamFailure = e
                throw e
            }
        }
        try {
            client.preparePost(endpoint) {
                authorize()
                contentType(ContentType.Application.Json)
                setBody(requestBody(request, stream = true).toString())
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw mapError(response, response.bodyAsText())
                }
                val accumulator: StreamAccumulator = if (api == OpenAiApi.Responses) {
                    ResponsesStreamAccumulator()
                } else {
                    ChatStreamAccumulator()
                }
                val channel = response.bodyAsChannel()
                val dataLines = mutableListOf<String>()
                suspend fun dispatchEvent() {
                    if (dataLines.isEmpty()) return
                    val data = dataLines.joinToString("\n")
                    dataLines.clear()
                    accumulator.acceptEvent(data)?.let { emitDownstream(it) }
                }
                while (!accumulator.isDone) {
                    val line = channel.readLine()?.trimEnd('\r') ?: break
                    when {
                        line.isEmpty() -> dispatchEvent()
                        line.startsWith("data:") ->
                            dataLines += line.removePrefix("data:").removePrefix(" ")
                        else -> Unit
                    }
                }
                if (!accumulator.isDone) dispatchEvent()
                accumulator.finish()?.let { emitDownstream(it) }
            }
        } catch (e: Throwable) {
            if (e === downstreamFailure) throw e
            when (e) {
                is CancellationException, is KaitException -> throw e
                is ResponseException -> throw mapResponseException(e)
                is Exception -> throw ProviderException(
                    null,
                    "Could not reach provider at $messageEndpoint: ${redact(e.message ?: "")}",
                    sanitizedCause(e),
                )
                else -> throw e
            }
        }
    }

    /** Closes the HTTP client this model created (a caller-supplied client is left open); call once, after in-flight calls finish. */
    public fun close() {
        if (ownsClient) client.close()
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorize() {
        if (!apiKey.isNullOrBlank()) {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
        }
    }

    private suspend fun mapResponseException(e: ResponseException): Exception {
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
    private fun mapError(response: HttpResponse, bodyText: String): Exception {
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

    private fun redact(text: String): String {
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

    private fun sanitizedCause(e: Exception): Throwable {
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
            is InterruptedException -> InterruptedException(message)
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
    private fun providerError(error: JsonElement): KaitException {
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

    private fun bodyDescription(body: String, cause: Exception? = null): String {
        val offset = cause?.message?.let {
            Regex("""(?:offset|position) (\d+)""").find(it)?.groupValues?.get(1)
        }
        return "body length ${body.length} chars" +
            (offset?.let { ", parse offset $it" } ?: "")
    }

    // Text content is a string or a list of parts; parts of other types are skipped, anything else is malformed.
    private fun contentText(content: JsonElement?, textPartType: String, body: String): String = when (content) {
        null, is JsonNull -> ""
        is JsonArray -> buildString {
            for (element in content) {
                val part = element.objectOrNull() ?: throw malformedContent(body)
                if (part["type"].stringOrNull() == textPartType) {
                    append(part["text"].textOrNull() ?: throw malformedContent(body))
                }
            }
        }
        else -> content.textOrNull() ?: throw malformedContent(body)
    }

    // Refusal parts in order; one without string refusal text is malformed. Null when there are none.
    private fun refusalText(parts: JsonArray?, body: String): String? {
        val refusals = parts.orEmpty()
            .mapNotNull { it.objectOrNull() }
            .filter { it["type"].stringOrNull() == "refusal" }
            .map { it["refusal"].textOrNull() ?: throw malformedField("a refusal part without string refusal", body) }
        return if (refusals.isEmpty()) null else refusals.joinToString("")
    }

    private fun malformedField(what: String, body: String): ProviderException = ProviderException(
        null,
        "Provider sent $what (${bodyDescription(body)}). Check that the endpoint speaks the OpenAI " +
            "${if (api == OpenAiApi.Responses) "Responses" else "Chat Completions"} format, then retry.",
    )

    private fun malformedContent(body: String): ProviderException = ProviderException(
        null,
        "Provider sent message content that is neither text nor a list of parts with string text " +
            "(${bodyDescription(body)}). Check that the endpoint speaks the OpenAI " +
            "${if (api == OpenAiApi.Responses) "Responses" else "Chat Completions"} format, then retry.",
    )

    private fun invalidJson(body: String, cause: Exception? = null): ProviderException =
        ProviderException(
            null,
            "Provider returned invalid JSON (${bodyDescription(body, cause)}). " +
                "Check the provider status and request, then retry.",
            cause?.let { IllegalStateException(bodyDescription(body, it)) },
        )

    internal fun requestBody(request: ModelRequest, stream: Boolean): JsonObject {
        val unsupported = request.messages.firstNotNullOfOrNull { message ->
            when (message) {
                is Message.User -> message.parts.firstOrNull()
                is Message.Assistant -> message.parts.firstOrNull()
                else -> null
            }
        }
        if (unsupported != null) {
            throw KaitConfigurationException(
                "KAIT-E212",
                "Content part '${unsupported.type}' cannot be sent by this provider yet and " +
                    "would be dropped: remove the part, convert it to text, or use a provider " +
                    "that supports '${unsupported.type}' content.",
            )
        }
        return if (api == OpenAiApi.Responses) {
            responsesRequestBody(request, stream)
        } else {
            chatRequestBody(request, stream)
        }
    }

    private fun responsesRequestBody(request: ModelRequest, stream: Boolean): JsonObject =
        buildJsonObject {
            request.temperature?.let { put("temperature", it) }
            reasoningEffort?.let {
                putJsonObject("reasoning") { put("effort", it) }
            }
            if (request.tools.isNotEmpty()) put("tool_choice", "auto")
            put("store", false)
            for ((key, value) in extraBody) put(key, value)
            put("model", model)
            put("stream", stream)
            val instructions = request.messages
                .filterIsInstance<Message.System>()
                .joinToString("\n\n") { it.text }
            if (instructions.isNotEmpty()) put("instructions", instructions)
            putJsonArray("input") {
                for (message in request.messages) {
                    when (message) {
                        is Message.System -> Unit
                        is Message.User -> add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", message.text)
                            },
                        )
                        is Message.Assistant -> {
                            if (message.text.isNotEmpty() || message.toolCalls.isEmpty()) {
                                add(
                                    buildJsonObject {
                                        put("role", "assistant")
                                        put("content", message.text)
                                    },
                                )
                            }
                            for (call in message.toolCalls) {
                                add(
                                    buildJsonObject {
                                        put("type", "function_call")
                                        put("call_id", call.id)
                                        put("name", call.name)
                                        put("arguments", call.arguments.toString())
                                    },
                                )
                            }
                        }
                        is Message.ToolOutput -> add(
                            buildJsonObject {
                                put("type", "function_call_output")
                                put("call_id", message.toolCallId)
                                put("output", message.text)
                            },
                        )
                    }
                }
            }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    for (tool in request.tools) {
                        add(
                            buildJsonObject {
                                put("type", "function")
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                                put("strict", false)
                            },
                        )
                    }
                }
            }
            val responseSchema = request.responseSchema
            if (responseSchema != null && isObjectSchema(responseSchema)) {
                putJsonObject("text") {
                    putJsonObject("format") {
                        put("type", "json_schema")
                        put("name", request.responseSchemaName ?: "response")
                        put("strict", structuredOutputStrict)
                        put(
                            "schema",
                            if (structuredOutputStrict) {
                                strictSchema(responseSchema)
                            } else {
                                responseSchema
                            },
                        )
                    }
                }
            }
        }

    private fun chatRequestBody(request: ModelRequest, stream: Boolean): JsonObject = buildJsonObject {
        if (stream) {
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        request.temperature?.let { put("temperature", it) }
        reasoningEffort?.let { put("reasoning_effort", it) }
        if (request.tools.isNotEmpty()) put("tool_choice", "auto")
        for ((key, value) in extraBody) put(key, value)
        put("model", model)
        put("stream", stream)
        putJsonArray("messages") {
            for (message in request.messages) add(messageJson(message))
        }
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                for (tool in request.tools) {
                    add(
                        buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parameters)
                            }
                        },
                    )
                }
            }
        }
        val responseSchema = request.responseSchema
        if (responseSchema != null && isObjectSchema(responseSchema)) {
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", request.responseSchemaName ?: "response")
                    put("strict", structuredOutputStrict)
                    put(
                        "schema",
                        if (structuredOutputStrict) {
                            strictSchema(responseSchema)
                        } else {
                            responseSchema
                        },
                    )
                }
            }
        }
    }

    private fun messageJson(message: Message): JsonObject = when (message) {
        is Message.System -> buildJsonObject {
            put("role", "system")
            put("content", message.text)
        }
        is Message.User -> buildJsonObject {
            put("role", "user")
            put("content", message.text)
        }
        is Message.Assistant -> buildJsonObject {
            put("role", "assistant")
            put("content", message.text)
            if (message.toolCalls.isNotEmpty()) {
                putJsonArray("tool_calls") {
                    for (call in message.toolCalls) {
                        add(
                            buildJsonObject {
                                put("id", call.id)
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", call.name)
                                    put("arguments", call.arguments.toString())
                                }
                            },
                        )
                    }
                }
            }
        }
        is Message.ToolOutput -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("content", message.text)
        }
    }

    internal fun parseCompletion(bodyText: String): ModelResponse {
        val root = try {
            json.parseToJsonElement(bodyText).objectOrNull()
                ?: throw invalidJson(bodyText)
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw invalidJson(bodyText, e)
        }
        root["error"]?.takeUnless { it is JsonNull }
            ?.let { throw providerError(it) }
        val choice = root["choices"].arrayOrNull()?.firstOrNull().objectOrNull()
            ?: throw ProviderException(
                null,
                "Provider response had no choices (${bodyDescription(bodyText)}). " +
                    "Check the provider status and request, then retry.",
            )
        val message = choice["message"].objectOrNull()
            ?: throw malformedField("a choice without a message object", bodyText)
        val text = contentText(message["content"], "text", bodyText)
        val refusal = message["refusal"].stringOrNull()
            ?: refusalText(message["content"].arrayOrNull(), bodyText)
        val toolCalls = message["tool_calls"].arrayOrNull()?.map { element ->
            val call = element.objectOrNull() ?: throw malformedField("a tool call that is not an object", bodyText)
            val function = call["function"].objectOrNull()
            toolCall(
                id = call["id"].stringOrNull() ?: "",
                name = function?.get("name").stringOrNull() ?: "",
                rawArguments = function?.get("arguments").stringOrNull(),
            )
        } ?: emptyList()
        return ModelResponse(
            message = Message.Assistant(text, toolCalls),
            usage = parseUsage(root["usage"].objectOrNull(), "prompt_tokens", "completion_tokens"),
            finishReason = parseFinishReason(choice["finish_reason"].stringOrNull()),
        )
            .withRefusal(refusal)
    }

    internal fun parseResponses(bodyText: String): ModelResponse {
        val root = try {
            json.parseToJsonElement(bodyText).objectOrNull()
                ?: throw invalidJson(bodyText)
        } catch (e: ProviderException) {
            throw e
        } catch (e: Exception) {
            throw invalidJson(bodyText, e)
        }
        return responsesModelResponse(root, bodyText)
    }

    private fun checkResponseFailure(root: JsonObject, bodyText: String) {
        root["error"]?.takeUnless { it is JsonNull }
            ?.let { throw providerError(it) }
        if (root["status"].stringOrNull() == "failed") {
            throw ProviderException(
                null,
                "Provider response failed from $messageEndpoint " +
                    "(${bodyDescription(bodyText)}). " +
                    "Check the provider status and request, then retry.",
            )
        }
    }

    private fun noOutput(bodyText: String): ProviderException = ProviderException(
        null,
        "Provider response had no output (${bodyDescription(bodyText)}). " +
            "Check the provider status and request, then retry.",
    )

    private fun responsesFinishReason(status: String?, root: JsonObject?, hasToolCalls: Boolean): FinishReason {
        val incompleteReason = root?.get("incomplete_details").objectOrNull()
            ?.get("reason").stringOrNull()
        return when {
            status == "incomplete" && incompleteReason == "max_output_tokens" -> FinishReason.Length
            status == "incomplete" && incompleteReason == "content_filter" -> FinishReason.ContentFilter
            status == "incomplete" -> FinishReason.Unknown
            hasToolCalls -> FinishReason.ToolCalls
            else -> FinishReason.Stop
        }
    }

    private fun responsesModelResponse(root: JsonObject, bodyText: String): ModelResponse {
        checkResponseFailure(root, bodyText)
        val status = root["status"].stringOrNull()
        val output = root["output"].arrayOrNull() ?: throw noOutput(bodyText)
        val text = StringBuilder()
        val refusal = StringBuilder()
        val toolCalls = mutableListOf<ToolCall>()
        for (element in output) {
            val item = element.objectOrNull() ?: throw malformedField("an output item that is not an object", bodyText)
            when (item["type"].stringOrNull()) {
                "message" -> {
                    text.append(contentText(item["content"], "output_text", bodyText))
                    refusalText(item["content"].arrayOrNull(), bodyText)?.let { refusal.append(it) }
                }
                "function_call" -> toolCalls += toolCall(
                    id = item["call_id"].stringOrNull()
                        ?: item["id"].stringOrNull() ?: "",
                    name = item["name"].stringOrNull() ?: "",
                    rawArguments = item["arguments"].stringOrNull(),
                )
            }
        }
        if (text.isEmpty()) {
            root["output_text"].textOrNull()?.let { text.append(it) }
        }
        return ModelResponse(
            message = Message.Assistant(text.toString(), toolCalls),
            usage = parseUsage(root["usage"].objectOrNull(), "input_tokens", "output_tokens"),
            finishReason = responsesFinishReason(status, root, toolCalls.isNotEmpty()),
        )
            .withRefusal(refusal.toString().takeIf { it.isNotEmpty() })
    }

    private fun toolCall(id: String, name: String, rawArguments: String?): ToolCall {
        if (rawArguments.isNullOrBlank()) {
            return ToolCall(
                id,
                name,
                buildJsonObject { },
                argumentsError = "provider sent missing or blank JSON arguments " +
                    "for tool '$name'",
            )
        }
        argumentsOverLimit(rawArguments)?.let { return ToolCall(id, name, buildJsonObject { }, argumentsError = it) }
        val parsed = runCatching { json.parseToJsonElement(rawArguments) }.getOrNull()
        val arguments = parsed as? JsonObject
        return if (arguments != null) {
            ToolCall(id, name, arguments)
        } else {
            ToolCall(
                id,
                name,
                buildJsonObject { },
                argumentsError = "provider sent malformed or non-object JSON " +
                    "arguments (length ${rawArguments.length} chars)",
            )
        }
    }

    // Usage missing either count, or with one that is not a non-negative integer, is unknown: budgets then estimate.
    private fun parseUsage(usage: JsonObject?, inputKey: String, outputKey: String): Usage? {
        if (usage == null) return null
        val input = usage[inputKey].integralOrNull() ?: return null
        val output = usage[outputKey].integralOrNull() ?: return null
        return Usage(input, output)
    }

    private fun parseFinishReason(raw: String?): FinishReason = when (raw) {
        "stop" -> FinishReason.Stop
        "tool_calls", "function_call" -> FinishReason.ToolCalls
        "length" -> FinishReason.Length
        "content_filter" -> FinishReason.ContentFilter
        else -> FinishReason.Unknown
    }

    internal interface StreamAccumulator {
        val isDone: Boolean
        fun acceptEvent(data: String): ModelChunk?
        fun finish(): ModelChunk?
    }

    internal inner class ChatStreamAccumulator : StreamAccumulator {
        private val toolCalls = sortedMapOf<Int, PartialToolCall>()
        private var currentIndex: Int? = null
        private var usage: Usage? = null
        private var finishReason: FinishReason? = null
        private var emittedFinal = false

        override var isDone: Boolean = false
            private set

        override fun acceptEvent(data: String): ModelChunk? {
            if (isDone) return null
            val trimmedData = data.trim()
            if (trimmedData == "[DONE]") {
                isDone = true
                return finalChunk()
            }
            val parsed = runCatching { json.parseToJsonElement(trimmedData) }
            val root = parsed.getOrNull().objectOrNull()
                ?: throw ProviderException(
                    null,
                    "Provider sent a malformed streaming chunk " +
                        "(${bodyDescription(trimmedData, parsed.exceptionOrNull() as? Exception)}). " +
                        "Check the provider status and request, then retry.",
                )
            root["error"]?.takeUnless { it is JsonNull }
                ?.let { throw providerError(it) }
            root["usage"]?.takeUnless { it is JsonNull }?.let {
                usage = parseUsage(it.objectOrNull(), "prompt_tokens", "completion_tokens")
            }
            val choice = root["choices"].arrayOrNull()?.firstOrNull().objectOrNull()
                ?: return null
            choice["finish_reason"].stringOrNull()?.let {
                finishReason = parseFinishReason(it)
            }
            val delta = choice["delta"].objectOrNull() ?: return null
            val toolCallDeltas = delta["tool_calls"].arrayOrNull()
            toolCallDeltas?.forEach { element ->
                val call = element.objectOrNull()
                    ?: throw malformedField("a tool call delta that is not an object", trimmedData)
                val index = call["index"].integralOrNull()
                    ?: indexWithoutIndexField(call["id"].stringOrNull())
                currentIndex = index
                val partial = toolCalls.getOrPut(index) { PartialToolCall() }
                partial.adoptId(call["id"].stringOrNull())
                val function = call["function"].objectOrNull()
                partial.adoptName(function?.get("name").stringOrNull())
                function?.get("arguments").stringOrNull()?.let {
                    partial.arguments.append(it)
                }
            }
            val text = contentText(delta["content"], "text", trimmedData)
            val refusal = delta["refusal"].stringOrNull()
            return when {
                text.isNotEmpty() -> ModelChunk(textDelta = text).withRefusalDelta(refusal)
                refusal != null -> ModelChunk().withRefusalDelta(refusal)
                !toolCallDeltas.isNullOrEmpty() -> ModelChunk()
                else -> null
            }
        }

        // A delta without index continues the current call unless it names another id.
        private fun indexWithoutIndexField(id: String?): Int {
            val current = currentIndex ?: return 0
            val currentId = toolCalls.getValue(current).id
            val startsNext = !id.isNullOrEmpty() && currentId.isNotEmpty() && id != currentId
            return if (startsNext) toolCalls.lastKey() + 1 else current
        }

        override fun finish(): ModelChunk? {
            if (emittedFinal) return null
            if (!isDone && finishReason == null) {
                throw ProviderException(
                    null,
                    "Provider stream ended before a finish_reason or [DONE] was " +
                        "received, so the reply may be incomplete. Retry the " +
                        "request; if it repeats, check the provider connection.",
                )
            }
            return finalChunk()
        }

        private fun finalChunk(): ModelChunk? {
            if (emittedFinal) return null
            emittedFinal = true
            val calls = toolCalls.values.map { partial ->
                toolCall(partial.id, partial.name, partial.arguments.toString())
            }
            return ModelChunk(
                toolCalls = calls,
                usage = usage,
                finishReason = finishReason
                    ?: if (calls.isNotEmpty()) FinishReason.ToolCalls else FinishReason.Stop,
            )
        }
    }

    internal inner class ResponsesStreamAccumulator : StreamAccumulator {
        private val partialCalls = linkedMapOf<String, PartialToolCall>()
        private val keysByOutputIndex = mutableMapOf<Int, String>()
        private var currentKey: String? = null
        private var terminalChunk: ModelChunk? = null
        private var emittedFinal = false
        private var sawTextDelta = false
        private var sawRefusalDelta = false

        override var isDone: Boolean = false
            private set

        override fun acceptEvent(data: String): ModelChunk? {
            if (isDone) return null
            val trimmedData = data.trim()
            if (trimmedData == "[DONE]") {
                isDone = true
                return null
            }
            val parsed = runCatching { json.parseToJsonElement(trimmedData) }
            val root = parsed.getOrNull().objectOrNull()
                ?: throw ProviderException(
                    null,
                    "Provider sent a malformed streaming chunk " +
                        "(${bodyDescription(trimmedData, parsed.exceptionOrNull() as? Exception)}). " +
                        "Check the provider status and request, then retry.",
                )
            return when (root["type"].stringOrNull()) {
                "response.refusal.delta" -> {
                    val delta = root["delta"].let { delta ->
                        if (delta == null || delta is JsonNull) {
                            ""
                        } else {
                            delta.textOrNull() ?: throw malformedField("a refusal delta that is not a string", trimmedData)
                        }
                    }
                    if (delta.isNotEmpty()) sawRefusalDelta = true
                    if (delta.isNotEmpty()) ModelChunk().withRefusalDelta(delta) else null
                }
                "response.output_text.delta" -> {
                    val delta = root["delta"].let { delta ->
                        if (delta == null || delta is JsonNull) {
                            ""
                        } else {
                            delta.textOrNull() ?: throw malformedContent(trimmedData)
                        }
                    }
                    if (delta.isNotEmpty()) sawTextDelta = true
                    if (delta.isNotEmpty()) ModelChunk(textDelta = delta) else null
                }
                "response.output_item.added", "response.output_item.done" -> {
                    val item = root["item"].objectOrNull()
                    if (item?.get("type").stringOrNull() == "function_call") {
                        val partial = partialFor(
                            itemId = item?.get("id").stringOrNull(),
                            outputIndex = root["output_index"].integralOrNull(),
                            startsItem = root["type"].stringOrNull() == "response.output_item.added",
                        )
                        partial.adoptId(item?.get("call_id").stringOrNull())
                        partial.adoptItemId(item?.get("id").stringOrNull())
                        partial.adoptName(item?.get("name").stringOrNull())
                        item?.get("arguments").stringOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let {
                                partial.arguments.clear()
                                partial.arguments.append(it)
                            }
                        ModelChunk()
                    } else {
                        null
                    }
                }
                "response.function_call_arguments.delta" -> {
                    val partial = partialFor(
                        itemId = root["item_id"].stringOrNull(),
                        outputIndex = root["output_index"].integralOrNull(),
                        startsItem = false,
                    )
                    partial.adoptName(root["name"].stringOrNull())
                    root["delta"].stringOrNull()?.let { partial.arguments.append(it) }
                    ModelChunk()
                }
                "response.function_call_arguments.done" -> {
                    val partial = partialFor(
                        itemId = root["item_id"].stringOrNull(),
                        outputIndex = root["output_index"].integralOrNull(),
                        startsItem = false,
                    )
                    partial.adoptName(root["name"].stringOrNull())
                    root["arguments"].stringOrNull()?.let {
                        partial.arguments.clear()
                        partial.arguments.append(it)
                    }
                    ModelChunk()
                }
                "response.completed", "response.incomplete" -> {
                    isDone = true
                    terminalChunk = terminal(root, trimmedData)
                    terminalChunk
                }
                "response.failed" -> {
                    isDone = true
                    val response = root["response"].objectOrNull()
                    val error = response?.get("error")
                        ?.takeUnless { it is JsonNull }
                    if (error != null) throw providerError(error)
                    throw ProviderException(
                        null,
                        "Provider response failed from $messageEndpoint " +
                            "(${bodyDescription(trimmedData)}). " +
                            "Check the provider status and request, then retry.",
                    )
                }
                "error" -> {
                    isDone = true
                    throw providerError(root)
                }
                else -> {
                    root["error"]?.takeUnless { it is JsonNull }
                        ?.let { throw providerError(it) }
                    null
                }
            }
        }

        // A terminal response without output items completes from what was streamed; with nothing streamed it fails.
        private fun terminal(root: JsonObject, trimmedData: String): ModelChunk {
            val incompleteEvent = root["type"].stringOrNull() == "response.incomplete"
            val response = root["response"].objectOrNull()
            val streamed = sawTextDelta || sawRefusalDelta || partialCalls.isNotEmpty()
            val streamedCalls = partialCalls.values.map { partial ->
                toolCall(partial.id.ifEmpty { partial.itemId }, partial.name, partial.arguments.toString())
            }
            if (response != null && (!response["output"].arrayOrNull().isNullOrEmpty() || !streamed)) {
                val parsed = responsesModelResponse(response, trimmedData)
                val calls = parsed.message.toolCalls.ifEmpty { streamedCalls }
                return ModelChunk(
                    textDelta = if (sawTextDelta) "" else parsed.message.text,
                    toolCalls = calls,
                    usage = parsed.usage,
                    finishReason = if (calls.isNotEmpty() && parsed.finishReason == FinishReason.Stop) {
                        FinishReason.ToolCalls
                    } else {
                        parsed.finishReason
                    },
                )
                    .withRefusalDelta(if (sawRefusalDelta) null else parsed.refusal)
            }
            if (!streamed) throw noOutput(trimmedData)
            if (response == null) {
                return ModelChunk(
                    toolCalls = streamedCalls,
                    finishReason = when {
                        incompleteEvent -> FinishReason.Length
                        streamedCalls.isNotEmpty() -> FinishReason.ToolCalls
                        else -> FinishReason.Stop
                    },
                )
            }
            checkResponseFailure(response, trimmedData)
            val status = response["status"].stringOrNull() ?: if (incompleteEvent) "incomplete" else null
            return ModelChunk(
                toolCalls = streamedCalls,
                usage = parseUsage(response["usage"].objectOrNull(), "input_tokens", "output_tokens"),
                finishReason = responsesFinishReason(status, response, streamedCalls.isNotEmpty()),
            )
        }

        // An event names its call by item id, output index, or neither (the current call).
        private fun partialFor(itemId: String?, outputIndex: Int?, startsItem: Boolean): PartialToolCall {
            val id = itemId?.takeIf { it.isNotEmpty() }
            val key = id?.takeIf { it in partialCalls }
                ?: outputIndex?.let { keysByOutputIndex[it] }
                ?: id
                ?: outputIndex?.let { "#$it" }
                ?: currentKey?.takeUnless { startsItem }
                ?: "#new${partialCalls.size}"
            outputIndex?.let { keysByOutputIndex.putIfAbsent(it, key) }
            currentKey = key
            return partialCalls.getOrPut(key) { PartialToolCall() }
        }

        override fun finish(): ModelChunk? {
            if (emittedFinal) return null
            emittedFinal = true
            if (terminalChunk == null) {
                throw ProviderException(
                    null,
                    "Provider stream ended before response.completed or " +
                        "response.incomplete was received, so the reply may be " +
                        "incomplete. Retry the request; if it repeats, check " +
                        "the provider connection.",
                )
            }
            return null
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

private fun isObjectSchema(schema: JsonObject): Boolean =
    schema["type"].stringOrNull() == "object" || schema.containsKey("properties")

// Strict structured-output mode requires every property to be required.
internal fun strictSchema(schema: JsonObject): JsonObject {
    val result = LinkedHashMap<String, JsonElement>()
    for ((key, value) in schema) {
        result[key] = when {
            key == "properties" && value is JsonObject -> JsonObject(
                value.mapValues { (_, propertySchema) ->
                    (propertySchema as? JsonObject)?.let { strictSchema(it) } ?: propertySchema
                },
            )
            key == "items" && value is JsonObject -> strictSchema(value)
            key == "anyOf" && value is JsonArray -> JsonArray(
                value.map { (it as? JsonObject)?.let { obj -> strictSchema(obj) } ?: it },
            )
            else -> value
        }
    }
    val properties = result["properties"] as? JsonObject
    if (properties != null) {
        result["required"] = JsonArray(properties.keys.map { JsonPrimitive(it) })
        result["additionalProperties"] = JsonPrimitive(false)
    }
    return JsonObject(result)
}

// The first non-empty id and name win: some servers repeat them in every delta.
private class PartialToolCall {
    var id: String = ""
        private set
    var itemId: String = ""
        private set
    var name: String = ""
        private set
    val arguments: StringBuilder = StringBuilder()

    fun adoptId(value: String?) {
        if (id.isEmpty() && !value.isNullOrEmpty()) id = value
    }

    fun adoptItemId(value: String?) {
        if (itemId.isEmpty() && !value.isNullOrEmpty()) itemId = value
    }

    fun adoptName(value: String?) {
        if (name.isEmpty() && !value.isNullOrEmpty()) name = value
    }
}

private fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

private fun JsonElement?.arrayOrNull(): JsonArray? = this as? JsonArray

private fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

private fun JsonElement?.textOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

// A non-negative integer in any JSON notation (12, 12.0, 1.2e1, "12"); anything else reads as null.
private fun JsonElement?.integralOrNull(): Int? {
    val number = stringOrNull()?.trim()?.toBigDecimalOrNull() ?: return null
    if (number.signum() < 0 || number.precision() - number.scale() > 10) return null
    val integral = runCatching { number.toBigIntegerExact() }.getOrNull() ?: return null
    return integral.takeIf { it.bitLength() < Int.SIZE_BITS }?.toInt()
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

private val log = LoggerFactory.getLogger(OpenAiChatModel::class.java)
