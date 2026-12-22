package dev.ryvn.kait.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val json = Json { ignoreUnknownKeys = true }

internal fun JsonElement?.objectOrNull(): JsonObject? = this as? JsonObject

internal fun JsonElement?.arrayOrNull(): JsonArray? = this as? JsonArray

internal fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

internal fun JsonElement?.textOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

// A non-negative integer in any JSON notation (12, 12.0, 1.2e1, "12"); anything else reads as null.
internal fun JsonElement?.integralOrNull(): Int? {
    val number = stringOrNull()?.trim()?.toBigDecimalOrNull() ?: return null
    if (number.signum() < 0 || number.precision() - number.scale() > 10) return null
    val integral = runCatching { number.toBigIntegerExact() }.getOrNull() ?: return null
    return integral.takeIf { it.bitLength() < Int.SIZE_BITS }?.toInt()
}
