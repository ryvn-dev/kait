@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.MiddlewareBuilder
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What a run's agent is set up as: [document], the agent's manifest, under the [hash] of its content that names it. */
internal class AgentConfiguration(val document: JsonObject) {
    val hash: String = canonicalArgumentsHash(document).removePrefix("sha256:")

    /** The names of the agent's tools, in the order a request offers them. */
    val tools: List<String> = document.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
}

/**
 * The manifest [declared] by an agent's spec with what only the runtime knows added: which tool hands work to which child
 * agent, which [middleware] is Kait's own, what keeps runs ([store]) and conversations ([checkpointer]) and what those
 * can do, the version of Kait, and last what all of this leaves open ([notEstablished]). It names classes and flags, and
 * nothing a class was given: no URL, no key.
 */
internal fun configurationOf(
    declared: JsonObject,
    middleware: List<AgentMiddleware<*>>,
    store: ExecutionStore?,
    checkpointer: Checkpointer?,
    files: String? = null,
): JsonObject {
    val children = middleware.filterIsInstance<ChildRegistration<*>>().mapTo(mutableSetOf()) { it.name }
    val tools = declared.getValue("tools").jsonArray.map { it.jsonObject }.map { tool ->
        val name = tool.getValue("name").jsonPrimitive
        if (name.content in children) JsonObject(tool + ("delegatesTo" to name)) else tool
    }
    val hooks = declared.getValue("middleware").jsonArray.map { it.jsonObject }.zip(middleware) { entry, mw ->
        JsonObject(entry + ("origin" to JsonPrimitive(originOf(mw))))
    }
    val stores = buildJsonObject {
        put("execution", store?.let(::className))
        put("leases", store is RunLeases)
        put("records", store is RunRecords)
        put("files", files)
        put("conversation", checkpointer?.let { className((it as? ConversationStoreCheckpointer)?.store ?: it) })
        put("conversationVersions", historyMode(checkpointer))
    }
    val configuration = JsonObject(
        declared + mapOf(
            "tools" to JsonArray(tools),
            "middleware" to JsonArray(hooks),
            "stores" to stores,
            "kaitVersion" to JsonPrimitive(KAIT_VERSION),
        ),
    )
    return JsonObject(configuration + ("notEstablished" to notEstablished(configuration)))
}

/** The name of [part]'s class, or `custom` for one without a name, as [AgentMiddleware.middlewareName] has it. */
internal fun className(part: Any): String = part::class.simpleName ?: "custom"

/** The package of the module that holds more of Kait's own middleware; this module knows those by their class name only. */
private const val MIDDLEWARE_PACKAGE = "dev.ryvn.kait.middleware."

/** `kait` for middleware that Kait ships, `hook` for one hook of a `middleware { }` block, which it is named after, else `custom`. */
private fun originOf(middleware: AgentMiddleware<*>): String {
    val type = middleware::class.java.name
    return when {
        middleware.isBuiltIn() || type.startsWith(MIDDLEWARE_PACKAGE) -> "kait"
        type.startsWith(MiddlewareBuilder::class.java.name) -> "hook"
        else -> "custom"
    }
}
