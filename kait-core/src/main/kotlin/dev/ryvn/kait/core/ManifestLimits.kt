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
 * [manifest] with the limits of Kait's own [middleware] added to those it declares. Each counts over a whole turn; a second
 * one of a name is numbered `#2`, as the manifest numbers middleware.
 */
internal fun withMiddlewareLimits(manifest: JsonObject, middleware: List<AgentMiddleware<*>>): JsonObject {
    val seen = mutableMapOf<String, Int>()
    fun limit(name: String, max: Number): JsonObject {
        val count = seen.merge(name, 1, Int::plus)!!
        return buildJsonObject {
            put("name", if (count == 1) name else "$name#$count")
            put("scope", "turn")
            put("max", max)
        }
    }
    val added = middleware.flatMap { mw ->
        when (mw) {
            is ModelCallLimitMiddleware<*> -> listOf(limit("modelCalls", mw.maxModelCalls))
            is ToolCallLimitMiddleware<*> -> listOf(limit(mw.tool?.let { "toolCalls:$it" } ?: "toolCalls", mw.maxToolCalls))
            is BudgetMiddleware<*> -> listOfNotNull(mw.maxTokens?.let { limit("budgetTokens", it) }, mw.maxCost?.let { limit("budgetCost", it) })
            else -> emptyList()
        }
    }
    if (added.isEmpty()) return manifest
    val limits = manifest.getValue("limits").jsonObject
    return JsonObject(manifest + ("limits" to JsonObject(limits + ("declared" to JsonArray(limits.getValue("declared").jsonArray + added)))))
}
