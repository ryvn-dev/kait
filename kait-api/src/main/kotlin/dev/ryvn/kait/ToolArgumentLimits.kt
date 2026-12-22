package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The most characters one tool call's arguments may hold. */
private const val MAX_ARGUMENT_CHARS = 1_048_576

/** The deepest nesting of objects and arrays in one tool call's arguments. */
private const val MAX_ARGUMENT_DEPTH = 64

private fun tooLong(what: String) = "$what of arguments, over the limit of $MAX_ARGUMENT_CHARS (KAIT-E142)"

private const val TOO_DEEP = "arguments nested deeper than $MAX_ARGUMENT_DEPTH levels (KAIT-E142)"

/**
 * Why [json] is over the limits on tool-call arguments, or null; read before it is parsed. Later walks over deeper
 * arguments (hashing an approval, encoding the history) could not finish without overflowing the stack. Brackets
 * inside strings do not count.
 */
internal fun argumentsOverLimit(json: String): String? {
    if (json.length > MAX_ARGUMENT_CHARS) return tooLong("${json.length} characters")
    var depth = 0
    var inString = false
    var escaped = false
    for (c in json) {
        when {
            escaped -> escaped = false
            inString -> when (c) {
                '\\' -> escaped = true
                '"' -> inString = false
            }
            c == '"' -> inString = true
            c == '{' || c == '[' -> if (++depth > MAX_ARGUMENT_DEPTH) return TOO_DEEP
            c == '}' || c == ']' -> depth--
        }
    }
    return null
}

/** As the overload for text, for parsed [arguments], counted as compact JSON without escapes; walked without recursion. */
internal fun argumentsOverLimit(arguments: JsonObject): String? {
    val pending = ArrayDeque<Pair<JsonElement, Int>>()
    pending.addLast(arguments to 1)
    var chars = 0L
    while (pending.isNotEmpty()) {
        val (element, depth) = pending.removeLast()
        if (element is JsonPrimitive) {
            chars += element.content.length + if (element.isString) 2 else 0
        } else {
            if (depth > MAX_ARGUMENT_DEPTH) return TOO_DEEP
            val children: Collection<JsonElement> = if (element is JsonObject) element.values else element as JsonArray
            if (element is JsonObject) chars += element.keys.sumOf { it.length + 3L }
            chars += 1 + maxOf(children.size, 1)
            for (child in children) pending.addLast(child to depth + 1)
        }
        if (chars > MAX_ARGUMENT_CHARS) return tooLong("over $MAX_ARGUMENT_CHARS characters")
    }
    return null
}

/** [call] with the arguments a provider sent as [json], or without any and the reason it could not take them. */
internal fun parsedArguments(call: ToolCall, json: String): ToolCall {
    fun refused(problem: String) = ToolCall(call.id, call.name, JsonObject(emptyMap()), "provider sent $problem")
    if (json.isBlank()) return refused("missing or blank JSON arguments for tool '${call.name}'")
    argumentsOverLimit(json)?.let { return refused(it) }
    val arguments = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
        ?: return refused("malformed or non-object JSON arguments (length ${json.length} chars)")
    return ToolCall(call.id, call.name, arguments)
}
