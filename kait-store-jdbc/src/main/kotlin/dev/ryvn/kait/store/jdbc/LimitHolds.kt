package dev.ryvn.kait.store.jdbc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What the start of a step holds of the stored total [key]; a null [max] holds it over any limit, since a person let the call go. */
internal class LimitHold(val key: String, val amount: Long, val max: Long?)

/** The largest amount, maximum and total: every whole number up to it survives JSON and both databases. */
internal const val LARGEST_TOTAL: Long = 1L shl 53

/** The most characters of a total's key, which every database's index takes. */
private const val LONGEST_TOTAL_KEY = 512

/**
 * What the start of a step with [intent] holds, in the order of the keys, so that two starts take the totals in one order:
 * the field `limits` of the intent of a tool call or a turn step as the runtime writes it, and nothing for any other
 * payload. Throws [IllegalArgumentException] for a list that cannot be counted.
 */
internal fun limitHolds(intent: JsonElement?): List<LimitHold> {
    val call = (intent as? JsonObject)?.takeIf {
        it["v"] == JsonPrimitive(1) && textOf(it["tool"]) != null || textOf(it["step"]) != null && textOf(it["turn"]) != null
    } ?: return emptyList()
    val limits = call["limits"] as? JsonArray ?: return emptyList()
    val holds = limits.map { entry ->
        val limit = requireNotNull(entry as? JsonObject) { malformedLimits("an entry is not an object") }
        val key = requireNotNull(textOf(limit["key"])) { malformedLimits("an entry has no key") }
        require(isTotalKey(key)) {
            malformedLimits("a key is blank, over $LONGEST_TOTAL_KEY characters or has a NUL character")
        }
        val amount = requireNotNull(wholeOf(limit["amount"])) { malformedLimits("an amount is not a whole number from 0 to 2^53") }
        val max = if (limit["max"] == JsonNull) null else requireNotNull(wholeOf(limit["max"])) { malformedLimits("a max is not a whole number from 0 to 2^53") }
        require(max != null || textOf(call["approvalId"]) != null) { malformedLimits("a max is null without the approvalId of who let the call go over") }
        LimitHold(key, amount, max)
    }
    require(holds.distinctBy { it.key }.size == holds.size) { malformedLimits("two entries have one key") }
    return holds.sortedBy { it.key }
}

/** Throws [IllegalArgumentException] when no total is kept under [key], or [amount] is nothing a total can count. */
internal fun requireCountable(key: String, amount: Long) {
    require(isTotalKey(key)) {
        "Nothing was counted: the key of a total is blank, over $LONGEST_TOTAL_KEY characters or has a NUL character. Pass a text " +
            "that names what is counted, for whom and in which period, such as \"tokens/customer-7/2026-12-24\"."
    }
    require(amount in 0..LARGEST_TOTAL) { "Nothing was counted: $amount is not a whole number from 0 to 2^53. Pass what was used." }
}

/** True for a text a total can be kept under. */
internal fun isTotalKey(key: String): Boolean = key.isNotBlank() && key.length <= LONGEST_TOTAL_KEY && '\u0000' !in key

/** What the recorded start of a step with [intent] holds; a list that no start takes holds nothing. */
internal fun heldBy(intent: JsonElement?): List<LimitHold> = try {
    limitHolds(intent)
} catch (_: IllegalArgumentException) {
    emptyList()
}

private fun malformedLimits(what: String): String =
    "The step was not started: its intent has a list of limits in which $what, so nothing was held. Pass each limit as " +
        "{\"name\", \"key\", \"amount\", \"max\"}, as ExecutionStore.limitTotal says."

private fun textOf(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun wholeOf(value: JsonElement?): Long? =
    (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..LARGEST_TOTAL }
