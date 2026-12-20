package dev.ryvn.kait

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Experimental: a structured reply type, its JSON schema, and the check run on each reply. The schema is built at
 * construction: a type whose root is not a JSON object, or that has an unsupported schema, throws
 * [KaitConfigurationException] (KAIT-E207) from the constructor.
 */
@ExperimentalKaitApi
@OptIn(ExperimentalSerializationApi::class)
public class StructuredOutput<T>(
    /** Serializer that decodes the reply. */
    public val serializer: KSerializer<T>,
    /** Domain check on the decoded value; returns the error, or null to accept. */
    public val validator: (T) -> String? = { null },
) {
    /** JSON schema object sent to the model. */
    public val schema: JsonObject = schemaCache.getOrPut(JsonSchema.signature(serializer.descriptor)) {
        JsonSchema.objectRoot(serializer.descriptor, "Structured output")
    }

    /** Schema name sent to the provider: the serial name without its package. */
    public val schemaName: String = serializer.descriptor.serialName.substringAfterLast('.')

    /** Serial name of the type, used in error messages. */
    public val typeName: String = serializer.descriptor.serialName

    /** Checks one model [reply]: exactly one JSON object that decodes and passes [validator]. */
    public fun check(reply: String): StructuredCheck<T> {
        val json = extractJsonObject(reply)
        if (json != null && hasSecondJsonObject(reply)) {
            return StructuredCheck.Rejected(
                "several JSON objects in the reply; reply with one JSON object",
                StructuredOutputFailure.Parse,
                field = null,
                rawReply = reply,
                cause = null,
            )
        }
        if (json == null) {
            return StructuredCheck.Rejected(
                "no JSON object found in the reply",
                StructuredOutputFailure.Parse,
                field = null,
                rawReply = reply,
                cause = null,
            )
        }
        val element = try {
            structuredJson.parseToJsonElement(json)
        } catch (e: Exception) {
            return StructuredCheck.Rejected(
                cleanDecoderMessage(e.message),
                StructuredOutputFailure.Parse,
                field = structuredFieldOf(e),
                rawReply = reply,
                cause = e,
            )
        }
        return try {
            val value = structuredJson.decodeFromJsonElement(serializer, element)
            val domainError = validator(value)
            if (domainError == null) {
                StructuredCheck.Accepted(value)
            } else {
                StructuredCheck.Rejected(
                    "domain validation failed: $domainError",
                    StructuredOutputFailure.Domain,
                    field = null,
                    rawReply = reply,
                    cause = null,
                )
            }
        } catch (e: Exception) {
            StructuredCheck.Rejected(
                cleanDecoderMessage(e.message),
                StructuredOutputFailure.Schema,
                field = structuredFieldOf(e),
                rawReply = reply,
                cause = e,
            )
        }
    }
}

/** Experimental: result of [StructuredOutput.check]. */
@ExperimentalKaitApi
public sealed interface StructuredCheck<out T> {
    /** The reply decoded to [value] and passed the validator. */
    public class Accepted<T> internal constructor(
        /** The decoded value. */
        public val value: T,
    ) : StructuredCheck<T>

    /** The reply was rejected; [error] is the feedback for a repair turn. */
    public class Rejected internal constructor(
        /** Why the reply was rejected, phrased for the repair prompt. */
        public val error: String,
        /** Failure category: parse, schema, or domain. */
        public val kind: StructuredOutputFailure,
        /** Offending field when the decoder named one, else null. */
        public val field: String?,
        /** The rejected reply text. */
        public val rawReply: String,
        /** Decoder or validator exception, or null for parse-shape and domain failures. */
        public val cause: Throwable?,
    ) : StructuredCheck<Nothing>
}

internal fun cleanDecoderMessage(message: String?): String {
    val cleaned = (message ?: "the reply could not be decoded")
        .substringBefore("\nJSON input:")
        .replace(Regex("""\s*Use '[^']*' in 'Json \{\}' builder[^.]*\."""), "")
        .lines()
        .filterNot { line ->
            listOf(
                "ignoreUnknownKeys", "JsonIgnoreUnknownKeys", "coerceInputValues",
                "allowTrailingComma", "Json {}",
            ).any { it in line }
        }
        .joinToString("\n")
        .trim()
    return cleaned.ifEmpty { "the reply could not be decoded" }
}

@OptIn(ExperimentalSerializationApi::class)
private fun structuredFieldOf(error: Exception): String? {
    if (error is kotlinx.serialization.MissingFieldException) {
        error.missingFields.firstOrNull()?.let { return it }
    }
    val message = error.message ?: return null
    Regex("""unknown key '([^']+)'(?: at path: \$((?:\.[A-Za-z_][A-Za-z0-9_]*|\[\d+])*))?""")
        .find(message)?.let { match ->
            val parent = match.groupValues[2].removePrefix(".")
            return if (parent.isEmpty()) match.groupValues[1] else "$parent.${match.groupValues[1]}"
        }
    Regex("""at path: \$((?:\.[A-Za-z_][A-Za-z0-9_]*|\[\d+])+)""")
        .find(message)?.let { return it.groupValues[1].removePrefix(".") }
    return Regex("""[Ff]ield '([^']+)'""").find(message)?.groupValues?.get(1)
}

private val schemaCache =
    java.util.concurrent.ConcurrentHashMap<String, kotlinx.serialization.json.JsonObject>()

private val structuredJson = Json

private fun extractJsonObject(text: String): String? {
    val range = jsonObjectRange(text, 0) ?: return null
    return text.substring(range)
}

private fun hasSecondJsonObject(text: String): Boolean {
    val first = jsonObjectRange(text, 0) ?: return false
    var i = first.last + 1
    while (i < text.length) {
        if (text[i] != '{') {
            i++
            continue
        }
        val candidate = jsonObjectRange(text, i, requireBalanced = true) ?: return false
        val parsed = runCatching {
            structuredJson.parseToJsonElement(text.substring(candidate))
        }.getOrNull()
        if (parsed is kotlinx.serialization.json.JsonObject) return true
        i = candidate.last + 1
    }
    return false
}

private fun jsonObjectRange(
    text: String,
    from: Int,
    requireBalanced: Boolean = false,
): IntRange? {
    val start = text.indexOf('{', from)
    if (start < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val ch = text[i]
        when {
            escaped -> escaped = false
            inString && ch == '\\' -> escaped = true
            ch == '"' -> inString = !inString
            !inString && ch == '{' -> depth++
            !inString && ch == '}' -> {
                depth--
                if (depth == 0) return start..i
            }
        }
    }
    return if (requireBalanced) null else start until text.length
}
