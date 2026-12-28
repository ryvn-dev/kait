@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.AgentRuntime
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.createAgent
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/** Experimental: the built-in runtime; adds retry middleware when `maxRetries > 0` and none is registered. */
@ExperimentalKaitApi
public object KaitRuntime : AgentRuntime {
    override val name: String = "kait"

    override fun <C> agent(spec: AgentSpec<C>): Agent<C> {
        val middleware = if (spec.maxRetries > 0 && spec.middleware.none { it is RetryMiddleware<*> }) {
            spec.middleware + RetryMiddleware<C>(spec.maxRetries)
        } else {
            spec.middleware
        }
        return LoopAgent(spec, middleware).also { warnWithoutLeases(spec) }
    }

    private fun warnWithoutLeases(spec: AgentSpec<*>) {
        val store = spec.executionStore ?: return
        val writeTools = spec.tools.filter { it.writes }.map { it.name }
        if (store !is RunLeases && writeTools.isNotEmpty()) logStoreWithoutLeases(className(store), writeTools)
    }
}

/**
 * Creates a [SimpleAgent], with no typed context, on the built-in [KaitRuntime] from the builder block; a model is
 * required (KAIT-E216). Unless the block changes them, a run is bounded by 8 model rounds and 120 seconds, a failed model
 * call is retried 3 times, and no history is kept. One agent is safe to share between concurrent calls.
 */
public fun createAgent(block: AgentBuilder<Unit>.() -> Unit): SimpleAgent {
    var built: LoopAgent<Unit>? = null
    val capturing = object : AgentRuntime {
        override val name: String get() = KaitRuntime.name

        @Suppress("UNCHECKED_CAST")
        override fun <C> agent(spec: AgentSpec<C>): Agent<C> = KaitRuntime.agent(spec).also { built = it as LoopAgent<Unit> }
    }
    val agent = capturing.createAgent(block)
    built?.let { simpleAgents[agent] = WeakReference(it) }
    return agent
}

/** [createAgent] with the [model] as an argument; a `model` set in the block replaces it. */
public fun createAgent(model: ChatModel, block: AgentBuilder<Unit>.() -> Unit): SimpleAgent = createAgent {
    this.model = model
    block()
}

/**
 * The agent each [SimpleAgent] of [createAgent] forwards to, so a parent can run it as a child. Key and value are both held
 * weakly: a value held strongly would keep its own key for ever when a model, tool or store of the agent refers back to
 * the object that owns the agent. The [SimpleAgent] holds the same agent itself, so the value lives as long as its key.
 */
private val simpleAgents: MutableMap<SimpleAgent, WeakReference<LoopAgent<Unit>>> = Collections.synchronizedMap(WeakHashMap())

/** The built-in agent [agent] forwards to, when [createAgent] of this module built it; else null. */
internal fun simpleAgentDelegate(agent: SimpleAgent): LoopAgent<Unit>? = simpleAgents[agent]?.get()

/** Creates an [Agent] with typed per-run context [C] on the built-in [KaitRuntime] from the builder block; a model is required. */
@JvmName("createAgentWithContext")
public fun <C> createAgent(block: AgentBuilder<C>.() -> Unit): Agent<C> =
    KaitRuntime.createAgent<C>(block)

/** [createAgent] with typed context [C] and the [model] as an argument; a `model` set in the block replaces it. */
@JvmName("createAgentWithContext")
public fun <C> createAgent(model: ChatModel, block: AgentBuilder<C>.() -> Unit): Agent<C> = createAgent<C> {
    this.model = model
    block()
}
