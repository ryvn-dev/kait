package dev.ryvn.kait.openai

/** The most characters of one tool call's raw arguments the adapter parses. */
internal const val MAX_TOOL_ARGUMENT_CHARS: Int = 1_048_576

/** The deepest nesting of objects and arrays in one tool call's arguments the adapter parses. */
internal const val MAX_TOOL_ARGUMENT_DEPTH: Int = 64

/**
 * Why [raw] tool-call arguments are refused before they are parsed, or null: over [MAX_TOOL_ARGUMENT_CHARS] characters
 * or nested deeper than [MAX_TOOL_ARGUMENT_DEPTH], which later walks over the arguments (hashing an approval, encoding
 * the history) could not finish without overflowing the stack. Brackets inside strings do not count; one pass, no
 * recursion.
 */
internal fun argumentsOverLimit(raw: String): String? {
    if (raw.length > MAX_TOOL_ARGUMENT_CHARS) {
        return "provider sent ${raw.length} characters of arguments, over the limit of $MAX_TOOL_ARGUMENT_CHARS " +
            "(KAIT-E142)"
    }
    var depth = 0
    var inString = false
    var escaped = false
    for (c in raw) {
        when {
            escaped -> escaped = false
            inString -> when (c) {
                '\\' -> escaped = true
                '"' -> inString = false
            }
            c == '"' -> inString = true
            c == '{' || c == '[' -> if (++depth > MAX_TOOL_ARGUMENT_DEPTH) {
                return "provider sent arguments nested deeper than $MAX_TOOL_ARGUMENT_DEPTH levels (KAIT-E142)"
            }
            c == '}' || c == ']' -> depth--
        }
    }
    return null
}
