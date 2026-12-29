@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.charsets.TooLongLineException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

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
 * [extraBody]; and an HTTP client Kait creates, which waits 10 s to
 * connect and 10 minutes for the next byte, has no limit on a whole call (the agent's timeouts set that), and names
 * itself `kait/<version>` unless you set a User-Agent. A reply over 32 MiB or a stream event over 16 MiB is refused.
 *
 * Without [apiKey], the key in the environment variable `OPENAI_API_KEY` is sent to `https://api.openai.com` and to no
 * other server; a key you pass goes to whatever [baseUrl] names. No key at all throws KaitConfigurationException
 * (KAIT-E225) for OpenAI's own host, which needs one, and sends no Authorization header to another. With a key, a plain
 * `http` [baseUrl] to a host other than this machine throws KaitConfigurationException (KAIT-E224), since the key would
 * go unencrypted. [configureClient] applies only when
 * [httpClient] is null. Each top-level [extraBody] field
 * replaces the whole field Kait sets by default, never merging into it: `temperature`, `tool_choice`,
 * `reasoning_effort` or `reasoning`, `store`, and on a stream `stream_options`, whose `include_usage` is how streamed
 * usage reaches budgets. `model`, `stream` and `messages` or `input` are always Kait's; `instructions`, `tools` and the
 * structured-output format (`response_format`, or the whole `text` object on Responses) are Kait's whenever the request
 * has them, and an [extraBody] value goes through otherwise. Some reasoning models need reasoningEffort = "none" for
 * tool calling. Files of a user message go out in the request: images (png, jpeg, gif, webp), PDF and audio (wav, mp3),
 * in the form each [api] takes, for a [model] that reads them; any other type throws KaitConfigurationException
 * (KAIT-E212) before anything is sent. Returns the [OpenAiChatModel], so a caller that passed no [httpClient] can
 * [OpenAiChatModel.close] the client it created.
 */
public fun openAi(
    model: String,
    apiKey: ApiKey? = defaultApiKey(),
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: String? = null,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    model = model,
    apiKey = apiKey,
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
    apiKey: ApiKey? = defaultApiKey(),
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: String? = null,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    allowKeyOverHttp: Boolean,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    model, apiKey, baseUrl, api, reasoningEffort, structuredOutputStrict, extraBody, httpClient, configureClient,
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
    apiKey: ApiKey? = defaultApiKey(),
    baseUrl: String = "https://api.openai.com/v1",
    api: OpenAiApi = OpenAiApi.ChatCompletions,
    reasoningEffort: ReasoningEffort,
    structuredOutputStrict: Boolean = true,
    extraBody: JsonObject = JsonObject(emptyMap()),
    httpClient: HttpClient? = null,
    allowKeyOverHttp: Boolean = false,
    configureClient: HttpClientConfig<*>.() -> Unit = {},
): OpenAiChatModel = OpenAiChatModel(
    model, apiKey, baseUrl, api, reasoningEffort.value, structuredOutputStrict, extraBody, httpClient,
    configureClient, allowKeyOverHttp,
)

/**
 * OpenAI [ChatModel] that [openAi] returns, for OpenAI and OpenAI-compatible endpoints; Kotlin names spell the
 * provider `OpenAi`. [api] is which OpenAI HTTP API it speaks, and [providerKind] is always `openai`. The other
 * settings (key, base URL, reasoning effort, strictness, extra body) are constructor arguments, not
 * properties, so the API key can never be read back from the instance. As [openAi], it refuses a missing key for
 * `api.openai.com` (KAIT-E225) and an API key over plain `http` to another host (KAIT-E224). One instance may serve concurrent calls; call [close] once in-flight calls
 * finish.
 */
public class OpenAiChatModel internal constructor(
    private val model: String,
    apiKey: ApiKey?,
    baseUrl: String,
    /** Which OpenAI HTTP API this model speaks; defaults to [OpenAiApi.ChatCompletions]. */
    public val api: OpenAiApi,
    reasoningEffort: String?,
    structuredOutputStrict: Boolean,
    extraBody: JsonObject,
    httpClient: HttpClient?,
    configureClient: HttpClientConfig<*>.() -> Unit,
    allowKeyOverHttp: Boolean,
) : ChatModel, AutoCloseable {

    /** The model named [model] at [baseUrl], with [apiKey] and the other settings as in [openAi]. */
    public constructor(
        model: String,
        apiKey: ApiKey? = defaultApiKey(),
        baseUrl: String = "https://api.openai.com/v1",
        api: OpenAiApi = OpenAiApi.ChatCompletions,
        reasoningEffort: String? = null,
        structuredOutputStrict: Boolean = true,
        extraBody: JsonObject = JsonObject(emptyMap()),
        httpClient: HttpClient? = null,
        configureClient: HttpClientConfig<*>.() -> Unit = {},
    ) : this(
        model, apiKey, baseUrl, api, reasoningEffort, structuredOutputStrict, extraBody, httpClient, configureClient,
        allowKeyOverHttp = false,
    )

    private val key: String? = keyFor(apiKey, baseUrl)

    init {
        requireKeyForOpenAi(key, baseUrl)
        requireKeySentOverTls(key, baseUrl, allowKeyOverHttp)
    }

    /** Provider kind reported in the agent manifest; always `openai`. */
    override val providerKind: String = "openai"

    /** Experimental: the model name every request sends, which the agent manifest holds. */
    @ExperimentalKaitApi
    override val modelName: String get() = model

    private val endpoint: String = baseUrl.trimEnd('/') + api.path
    private val messageEndpoint: String = endpoint
        .substringBefore('?')
        .substringBefore('#')
        .replace(Regex("""^([A-Za-z][A-Za-z0-9+.-]*://)[^/]*@"""), "$1")
        .replace(Regex("""^(//)[^/]*@"""), "$1")
    private val requestWriter =
        OpenAiRequestWriter(model, api, reasoningEffort, structuredOutputStrict, extraBody, openAiLimits = isOpenAiOverTls(baseUrl))
    private val errors = OpenAiErrors(key, api, endpoint, messageEndpoint)
    private val responseReader = OpenAiResponseReader(messageEndpoint, errors)
    private val ownsClient: Boolean = httpClient == null
    private val client: HttpClient = httpClient ?: HttpClient(CIO) {
        expectSuccess = false
        engine {
            requestTimeout = 0
            endpoint {
                connectTimeout = 10_000
                socketTimeout = SILENT_CONNECTION_MILLIS
            }
        }
        install("KaitUserAgent") {
            sendPipeline.intercept(HttpSendPipeline.Before) {
                if (HttpHeaders.UserAgent !in context.headers) context.headers[HttpHeaders.UserAgent] = userAgent
            }
        }
        configureClient()
    }

    /** Runs one non-streaming completion; a 400 that rejects the native response schema is retried once with the prompt schema only. Throws [RateLimitException] (KAIT-E302) on HTTP 429 and [ProviderException] (KAIT-E301) on an HTTP 429 for an exhausted quota (`insufficient_quota`, not retried) and on other provider or network failures, an unsendable content part fails before any HTTP call (KAIT-E212), what the file store throws while the files of a message are read is thrown as it is, and cancellation propagates unwrapped. */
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
        // Before the try: a file store that fails is not a provider that cannot be reached.
        val body = requestWriter.requestBody(request, stream = false).toString()
        var requestId: String? = null
        try {
            return client.preparePost(endpoint) {
                authorize()
                contentType(ContentType.Application.Json)
                setBody(body)
            }.execute { response ->
                requestId = response.providerRequestId()
                logAnswer(response)
                if (!response.status.isSuccess()) throw errors.mapError(response, response.textUpTo(MAX_ERROR_BYTES))
                val bodyText = response.textWithin(MAX_REPLY_BYTES)
                    ?: throw errors.tooLarge("a reply", MAX_REPLY_BYTES)
                if (api == OpenAiApi.Responses) {
                    responseReader.parseResponses(bodyText)
                } else {
                    responseReader.parseCompletion(bodyText)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProviderException) {
            throw e.withRequestId(requestId)
        } catch (e: KaitException) {
            throw e
        } catch (e: ResponseException) {
            throw errors.mapResponseException(e)
        } catch (e: Exception) {
            throw errors.unreachable(e, requestId)
        }
    }

    /** Cold flow streaming one completion per collection; provider failures throw from the flow ([ProviderException] KAIT-E301, [RateLimitException] KAIT-E302, KAIT-E212 for unsendable content parts), cancelling collection cancels the HTTP call, and collector exceptions propagate as-is. Unlike [complete], a 400 that rejects the native response schema is not retried with the prompt schema: it throws [ProviderException]. */
    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        val body = requestWriter.requestBody(request, stream = true).toString()
        var downstreamFailure: Throwable? = null
        var requestId: String? = null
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
                setBody(body)
            }.execute { response ->
                requestId = response.providerRequestId()
                logAnswer(response)
                if (!response.status.isSuccess()) {
                    throw errors.mapError(response, response.textUpTo(MAX_ERROR_BYTES))
                }
                val accumulator: StreamAccumulator = if (api == OpenAiApi.Responses) {
                    ResponsesStreamAccumulator(responseReader, errors, messageEndpoint)
                } else {
                    ChatStreamAccumulator(responseReader, errors)
                }
                val channel = response.bodyAsChannel()
                val dataLines = mutableListOf<String>()
                var dataChars = 0L
                suspend fun dispatchEvent() {
                    if (dataLines.isEmpty()) return
                    val data = dataLines.joinToString("\n")
                    dataLines.clear()
                    dataChars = 0
                    accumulator.acceptEvent(data)?.let { emitDownstream(it) }
                }
                while (!accumulator.isDone) {
                    val line = channel.readEventLine(MAX_STREAM_EVENT_BYTES)?.trimEnd('\r') ?: break
                    when {
                        line.isEmpty() -> dispatchEvent()
                        line.startsWith("data:") -> {
                            dataChars += line.length
                            if (dataChars > MAX_STREAM_EVENT_BYTES) {
                                throw errors.tooLarge("a stream event", MAX_STREAM_EVENT_BYTES)
                            }
                            dataLines += line.removePrefix("data:").removePrefix(" ")
                        }
                        else -> Unit
                    }
                }
                if (!accumulator.isDone) dispatchEvent()
                accumulator.finish()?.let { emitDownstream(it) }
            }
        } catch (e: Throwable) {
            if (e === downstreamFailure) throw e
            when (e) {
                is ProviderException -> throw e.withRequestId(requestId)
                is CancellationException, is KaitException -> throw e
                is ResponseException -> throw errors.mapResponseException(e)
                is TooLongLineException -> throw errors.tooLarge("a stream event", MAX_STREAM_EVENT_BYTES).withRequestId(requestId)
                is Exception -> throw errors.unreachable(e, requestId)
                else -> throw e
            }
        }
    }

    /** Closes the HTTP client this model created (a caller-supplied client is left open); call once, after in-flight calls finish. */
    override fun close() {
        if (ownsClient) client.close()
    }

    /** One line with the provider's id of the call, when it sent one: INFO for a refused call, DEBUG for an answered one. */
    private fun logAnswer(response: HttpResponse) {
        val requestId = response.providerRequestId() ?: return
        val refused = !response.status.isSuccess()
        (if (refused) log.atInfo() else log.atDebug())
            .addKeyValue("status", response.status.value)
            .addKeyValue("api", api)
            .addKeyValue("model", model)
            .addKeyValue("requestId", requestId)
            .log(if (refused) "The provider refused a model call" else "The provider answered a model call")
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authorize() {
        if (key != null) {
            header(HttpHeaders.Authorization, "Bearer $key")
        }
    }
}

private val log = LoggerFactory.getLogger(OpenAiChatModel::class.java)

/** How long a connection may stay silent, as long as the official OpenAI clients wait. */
private const val SILENT_CONNECTION_MILLIS = 600_000L

/** `kait/<version>`, or `kait` when the classes do not come from a jar with its version in the manifest. */
private val userAgent: String =
    "kait" + OpenAiChatModel::class.java.`package`?.implementationVersion?.let { "/$it" }.orEmpty()
