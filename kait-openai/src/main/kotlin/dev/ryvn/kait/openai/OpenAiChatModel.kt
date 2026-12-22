@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.openai

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.Usage
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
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
import kotlinx.serialization.json.JsonNull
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
    reasoningEffort: String?,
    structuredOutputStrict: Boolean,
    extraBody: JsonObject,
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
    private val requestWriter =
        OpenAiRequestWriter(model, api, reasoningEffort, structuredOutputStrict, extraBody)
    private val errors = OpenAiErrors(apiKey, api, endpoint, messageEndpoint)
    private val responseReader = OpenAiResponseReader(messageEndpoint, errors)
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
                setBody(requestWriter.requestBody(request, stream = false).toString())
            }
            val bodyText = response.bodyAsText()
            if (!response.status.isSuccess()) throw errors.mapError(response, bodyText)
            return if (api == OpenAiApi.Responses) {
                responseReader.parseResponses(bodyText)
            } else {
                responseReader.parseCompletion(bodyText)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KaitException) {
            throw e
        } catch (e: ResponseException) {
            throw errors.mapResponseException(e)
        } catch (e: Exception) {
            throw ProviderException(
                null,
                "Could not reach provider at $messageEndpoint: ${errors.redact(e.message ?: "")}",
                errors.sanitizedCause(e),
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
                setBody(requestWriter.requestBody(request, stream = true).toString())
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    throw errors.mapError(response, response.bodyAsText())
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
                is ResponseException -> throw errors.mapResponseException(e)
                is Exception -> throw ProviderException(
                    null,
                    "Could not reach provider at $messageEndpoint: ${errors.redact(e.message ?: "")}",
                    errors.sanitizedCause(e),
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
                        "(${errors.bodyDescription(trimmedData, parsed.exceptionOrNull() as? Exception)}). " +
                        "Check the provider status and request, then retry.",
                )
            root["error"]?.takeUnless { it is JsonNull }
                ?.let { throw errors.providerError(it) }
            root["usage"]?.takeUnless { it is JsonNull }?.let {
                usage = responseReader.parseUsage(it.objectOrNull(), "prompt_tokens", "completion_tokens")
            }
            val choice = root["choices"].arrayOrNull()?.firstOrNull().objectOrNull()
                ?: return null
            choice["finish_reason"].stringOrNull()?.let {
                finishReason = responseReader.parseFinishReason(it)
            }
            val delta = choice["delta"].objectOrNull() ?: return null
            val toolCallDeltas = delta["tool_calls"].arrayOrNull()
            toolCallDeltas?.forEach { element ->
                val call = element.objectOrNull()
                    ?: throw errors.malformedField("a tool call delta that is not an object", trimmedData)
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
            val text = responseReader.contentText(delta["content"], "text", trimmedData)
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
                responseReader.toolCall(partial.id, partial.name, partial.arguments.toString())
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
                        "(${errors.bodyDescription(trimmedData, parsed.exceptionOrNull() as? Exception)}). " +
                        "Check the provider status and request, then retry.",
                )
            return when (root["type"].stringOrNull()) {
                "response.refusal.delta" -> {
                    val delta = root["delta"].let { delta ->
                        if (delta == null || delta is JsonNull) {
                            ""
                        } else {
                            delta.textOrNull() ?: throw errors.malformedField("a refusal delta that is not a string", trimmedData)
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
                            delta.textOrNull() ?: throw errors.malformedContent(trimmedData)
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
                    if (error != null) throw errors.providerError(error)
                    throw ProviderException(
                        null,
                        "Provider response failed from $messageEndpoint " +
                            "(${errors.bodyDescription(trimmedData)}). " +
                            "Check the provider status and request, then retry.",
                    )
                }
                "error" -> {
                    isDone = true
                    throw errors.providerError(root)
                }
                else -> {
                    root["error"]?.takeUnless { it is JsonNull }
                        ?.let { throw errors.providerError(it) }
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
                responseReader.toolCall(partial.id.ifEmpty { partial.itemId }, partial.name, partial.arguments.toString())
            }
            if (response != null && (!response["output"].arrayOrNull().isNullOrEmpty() || !streamed)) {
                val parsed = responseReader.responsesModelResponse(response, trimmedData)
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
            if (!streamed) throw errors.noOutput(trimmedData)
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
            responseReader.checkResponseFailure(response, trimmedData)
            val status = response["status"].stringOrNull() ?: if (incompleteEvent) "incomplete" else null
            return ModelChunk(
                toolCalls = streamedCalls,
                usage = responseReader.parseUsage(response["usage"].objectOrNull(), "input_tokens", "output_tokens"),
                finishReason = responseReader.responsesFinishReason(status, response, streamedCalls.isNotEmpty()),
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

private val log = LoggerFactory.getLogger(OpenAiChatModel::class.java)
