@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.AgentRuntime
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.createAgent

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
        return LoopAgent(spec, middleware)
    }
}

/** Creates a [SimpleAgent], with no typed context, on the built-in [KaitRuntime] from the builder block; a model is required. */
public fun createAgent(block: AgentBuilder<Unit>.() -> Unit): SimpleAgent =
    createAgent(KaitRuntime, block)

@JvmName("createAgentWithContext")
/** Creates an [Agent] with typed per-run context [C] on the built-in [KaitRuntime] from the builder block; a model is required. */
public fun <C> createAgent(block: AgentBuilder<C>.() -> Unit): Agent<C> =
    createAgent<C>(KaitRuntime, block)
