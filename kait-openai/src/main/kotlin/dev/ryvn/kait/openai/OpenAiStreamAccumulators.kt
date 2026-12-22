package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.Usage
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal interface StreamAccumulator {
    val isDone: Boolean
    fun acceptEvent(data: String): ModelChunk?
    fun finish(): ModelChunk?
}

internal class ChatStreamAccumulator(
    private val reader: OpenAiResponseReader,
    private val errors: OpenAiErrors,
) : StreamAccumulator {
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
            usage = reader.parseUsage(it.objectOrNull(), "prompt_tokens", "completion_tokens")
        }
        val choice = root["choices"].arrayOrNull()?.firstOrNull().objectOrNull()
            ?: return null
        choice["finish_reason"].stringOrNull()?.let {
            finishReason = reader.parseFinishReason(it)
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
        val text = reader.contentText(delta["content"], "text", trimmedData)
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
            reader.toolCall(partial.id, partial.name, partial.arguments.toString())
        }
        return ModelChunk(
            toolCalls = calls,
            usage = usage,
            finishReason = finishReason
                ?: if (calls.isNotEmpty()) FinishReason.ToolCalls else FinishReason.Stop,
        )
    }
}

internal class ResponsesStreamAccumulator(
    private val reader: OpenAiResponseReader,
    private val errors: OpenAiErrors,
    private val messageEndpoint: String,
) : StreamAccumulator {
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
            reader.toolCall(partial.id.ifEmpty { partial.itemId }, partial.name, partial.arguments.toString())
        }
        if (response != null && (!response["output"].arrayOrNull().isNullOrEmpty() || !streamed)) {
            val parsed = reader.responsesModelResponse(response, trimmedData)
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
        reader.checkResponseFailure(response, trimmedData)
        val status = response["status"].stringOrNull() ?: if (incompleteEvent) "incomplete" else null
        return ModelChunk(
            toolCalls = streamedCalls,
            usage = reader.parseUsage(response["usage"].objectOrNull(), "input_tokens", "output_tokens"),
            finishReason = reader.responsesFinishReason(status, response, streamedCalls.isNotEmpty()),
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
