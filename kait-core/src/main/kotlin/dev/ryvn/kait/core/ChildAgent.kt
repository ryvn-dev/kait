@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolOrigin
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.WriteRepeat
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Experimental: lets this agent's model hand a task to [agent] under the tool [name], described to the model by
 * [description]. The model calls it with one `message`, the whole task; [agent] works on it as a turn of its own and
 * its answer is the call's result. [allow] decides each call before anything runs, as a write tool's `allow` does,
 * since the other agent may write.
 *
 * The delegation runs only in a turn (`start`, `resume`, `streamTurn`, `streamResume`), where a crash or a pause is
 * resumed from what was recorded: a resumed turn finds the same child run, reads its answer once it returned, and
 * never runs a write the child already recorded again. A child waiting for a person pauses the whole turn, and its
 * approvals are decided through this agent's run. `invoke`, `stream` and a run scope's tool port refuse a step that
 * calls it (KAIT-E135). The model must call it alone in its step; a step that calls it beside other tools runs none
 * of them and tells the model so (KAIT-E135).
 *
 * Both agents need the same execution store with run leases, such as one `InMemoryExecutionStore` or
 * `JdbcExecutionStore`, and turns need an owner (KAIT-E222). [agent] must come from `createAgent { }` (KAIT-E219), and
 * agents nest at most 8 deep (KAIT-E216). The child's answer text is kept in its run until the run is removed from
 * the store: treat it as sensitive as the conversation itself.
 */
@ExperimentalKaitApi
public fun <C> AgentBuilder<C>.childAgent(
    name: String,
    agent: Agent<C>,
    description: String,
    allow: suspend (message: String, context: C) -> ToolDecision,
) {
    val child = builtInAgent(agent) ?: throw KaitConfigurationException(
        "KAIT-E219",
        "childAgent '$name' was given an agent that createAgent { } of kait-core did not build, so it was not added. " +
            "Pass an agent built with createAgent { } (or createAgent<C> { }); a wrapper or another runtime's agent " +
            "cannot be resumed as a child run.",
    )
    val delegation = ToolsBuilder<C>().apply {
        externalTool(
            name, description, CHILD_INPUT,
            allow = { arguments, context ->
                val message = childMessage(arguments)
                if (message == null) {
                    ToolDecision.Deny("call $name with exactly one field, a non-blank \"message\" holding the whole task")
                } else {
                    allow(message, context)
                }
            },
            repeat = WriteRepeat.NewWrite,
        ) { _, _, _ -> throw outsideTurn(name) }
    }.build().single()
    tools { add(delegation.withOrigin(ToolOrigin.Kait)) }
    middleware { use(ChildRegistration(name, child)) }
}

/** The input every child agent tool takes: one non-blank message. */
internal val CHILD_INPUT: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("message") {
            put("type", "string")
            put("description", "The whole task for the agent: it sees nothing else of this conversation.")
        }
    }
    putJsonArray("required") { add("message") }
    put("additionalProperties", false)
}

/** The message of a child agent call's [arguments]; null unless they are exactly one non-blank `message`. */
internal fun childMessage(arguments: JsonObject): String? {
    if (arguments.keys != setOf("message")) return null
    val message = (arguments["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return message.takeIf { it.isNotBlank() }
}

/** KAIT-E135 for a child agent tool reached where its work could not be kept for a resume. */
internal fun outsideTurn(name: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E135",
    "Child agent '$name' was called by invoke, stream or a run scope's tool port, which cannot keep its work for a " +
        "resume, so it did not run and nothing of the step ran. Run the parent agent with start or streamTurn, and " +
        "resume it with resume or streamResume.",
)

/**
 * The registration of child agent [name] among an agent's middleware: it adds no hook, and the agent built from the
 * builder finds the child [agent] its tool delegates to through it.
 */
internal class ChildRegistration<C>(val name: String, val agent: LoopAgent<C>) : AgentMiddleware<C> {
    override val middlewareName: String get() = "childAgent"
}

/**
 * The child agents registered among [middleware], by tool name, checked as the agent is built: each has its tool,
 * shares the agent's [store], which keeps run leases, and agents nest at most [MAX_CHILD_DEPTH] deep (KAIT-E216).
 */
internal fun <C> childAgentsOf(
    middleware: List<AgentMiddleware<C>>,
    toolsByName: Map<String, Tool>,
    store: ExecutionStore?,
): Map<String, LoopAgent<C>> {
    @Suppress("UNCHECKED_CAST")
    val registrations = middleware.filterIsInstance<ChildRegistration<*>>() as List<ChildRegistration<C>>
    if (registrations.isEmpty()) return emptyMap()
    fun rejected(problem: String): Nothing =
        throw KaitConfigurationException("KAIT-E216", "Agent builder setting rejected: $problem The agent was not built.")
    val children = LinkedHashMap<String, LoopAgent<C>>()
    for (registration in registrations) {
        val name = registration.name
        if (children.put(name, registration.agent) != null) rejected("two child agents are named '$name'.")
        if (toolsByName[name] == null) rejected("child agent '$name' has no tool of its name; add it with childAgent only.")
        if (store !is RunLeases) {
            rejected(
                "child agent '$name' needs an executionStore with run leases, such as InMemoryExecutionStore or " +
                    "JdbcExecutionStore, set on this agent and the child agent alike.",
            )
        }
        if (registration.agent.executionStore !== store) {
            rejected("child agent '$name' has another executionStore than this agent; give both the same store instance.")
        }
    }
    val height = 1 + children.values.maxOf { it.height }
    if (height > MAX_CHILD_DEPTH) {
        rejected("child agents nest $height deep below this agent, and at most $MAX_CHILD_DEPTH are allowed.")
    }
    return children
}

/** The built-in agent behind [agent]: itself, or the one a [SimpleAgent] of `createAgent { }` forwards to; else null. */
@Suppress("UNCHECKED_CAST")
internal fun <C> builtInAgent(agent: Agent<C>): LoopAgent<C>? = when (agent) {
    is LoopAgent<*> -> agent as LoopAgent<C>
    is SimpleAgent -> simpleAgentDelegate(agent) as LoopAgent<C>?
    else -> null
}
