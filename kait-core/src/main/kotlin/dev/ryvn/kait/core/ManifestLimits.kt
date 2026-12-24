package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * A limit that one of Kait's own middleware sets on a turn, or on every run that shares a stored total. Its [name] is its
 * kind and its number among the limits of that kind, from 1 in the order they were added: `modelCalls#1`,
 * `toolCalls:<tool>#2`. The manifest lists it by that name, and a turn keeps its count under it.
 */
internal class MiddlewareLimit(
    val name: String,
    val max: Number,
    /** The run's counter for it; null for a budget, which adds up the usage instead. */
    val counter: String?,
    /** What it counts over: a whole turn, or every run with one key. */
    val scope: String = "turn",
    /** Why the limit is there, when the application said it. */
    val because: String? = null,
)

/** The limits that Kait's own [middleware] set, in order. */
internal fun middlewareLimits(middleware: List<AgentMiddleware<*>>): List<MiddlewareLimit> {
    val seen = mutableMapOf<String, Int>()
    return middleware.flatMap { mw ->
        fun limit(kind: String, max: Number, counter: String? = null, scope: String = "turn", because: String? = null) =
            MiddlewareLimit("$kind#${seen.merge(kind, 1, Int::plus)}", max, counter, scope, because)
        when (mw) {
            is ModelCallLimitMiddleware<*> -> listOf(limit("modelCalls", mw.maxModelCalls, mw.counterName))
            is ToolCallLimitMiddleware<*> ->
                listOf(limit(mw.tool?.let { "toolCalls:$it" } ?: "toolCalls", mw.maxToolCalls, mw.counterName, because = mw.because))
            is BudgetMiddleware<*> -> listOfNotNull(
                mw.maxTokens?.let { limit("budgetTokens", it, because = mw.because) },
                mw.maxCost?.let { limit("budgetCost", it, because = mw.because) },
            )
            is StoredBudgetMiddleware<*> -> listOf(limit(STORED_TOKENS, mw.maxTokens, scope = "storedKey", because = mw.because))
            else -> emptyList()
        }
    }
}

/** The name of each limit that Kait's own [middleware] count, by its counter, for the errors that name a limit. */
internal fun limitNamesByCounter(middleware: List<AgentMiddleware<*>>): Map<String, String> =
    middlewareLimits(middleware).mapNotNull { limit -> limit.counter?.let { it to limit.name } }.toMap()

/**
 * What a turn counted for one limit: [used], and what each of its calls, named `<step>:<index>`, holds of the limit from the
 * save that entered the step until the save that knows its end.
 */
internal class LimitCount(val used: Long, val held: Map<String, Long> = emptyMap()) {
    fun encode(): JsonObject = buildJsonObject {
        put("used", used)
        put("held", buildJsonObject { for ((call, amount) in held.toSortedMap()) put(call, amount) })
    }

    companion object {
        /** The largest count, which every JSON reader holds exactly. */
        const val MAX_COUNT: Long = 1L shl 53

        private val callName = Regex("[0-9]+:[0-9]+")

        fun decode(fields: JsonObject): LimitCount {
            val holds = fields.getValue("held").jsonObject
            return LimitCount(amountIn(fields, "used"), holds.mapValues { (call, _) ->
                require(callName.matches(call) && call.split(':').all { it.toIntOrNull() != null }) {
                    "a limit holds something for '$call', which is no call"
                }
                amountIn(holds, call)
            })
        }

        fun nameOf(at: CallPosition): String = "${at.step}:${at.index}"

        fun positionOf(call: String): CallPosition =
            CallPosition(call.substringBefore(':').toInt(), call.substringAfter(':').toInt())

        private fun amountIn(fields: JsonObject, key: String): Long =
            countLongIn(fields, key).also { require(it <= MAX_COUNT) { "the limit count $key is over 2^53" } }
    }
}

/**
 * The counts a turn [stored], by the names of their limits. Format 5 stores a count under its limit's kind and the position
 * of the middleware, `modelCalls@3`. Read by position, a count would be lost once another middleware is added before its
 * limit; the order within one kind stays.
 */
internal fun limitCountsByName(stored: Map<String, Int>): Map<String, Int> =
    stored.entries.groupBy { it.key.substringBeforeLast('@') }.flatMap { (kind, counts) ->
        counts.sortedBy { it.key.substringAfterLast('@').toIntOrNull() ?: Int.MAX_VALUE }
            .mapIndexed { index, count -> "$kind#${index + 1}" to count.value }
    }.toMap()

/** [manifest] with the limits of Kait's own [middleware] added to those it declares, each with what it counts over. */
internal fun withMiddlewareLimits(manifest: JsonObject, middleware: List<AgentMiddleware<*>>): JsonObject {
    val added = middlewareLimits(middleware).map { limit ->
        buildJsonObject {
            put("name", limit.name)
            put("scope", limit.scope)
            put("max", limit.max)
            limit.because?.let { put("because", it) }
        }
    }
    if (added.isEmpty()) return manifest
    val limits = manifest.getValue("limits").jsonObject
    return JsonObject(manifest + ("limits" to JsonObject(limits + ("declared" to JsonArray(limits.getValue("declared").jsonArray + added)))))
}
