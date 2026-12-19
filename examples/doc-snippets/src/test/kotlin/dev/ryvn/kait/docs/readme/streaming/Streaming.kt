package dev.ryvn.kait.docs.readme.streaming

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.SimpleAgent

suspend fun streamHaiku(agent: SimpleAgent) {
    // region stream
    agent.stream("Write a haiku about Kotlin.").collect { event ->
        when (event) {
            is AgentEvent.Token -> print(event.text)
            is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
            is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
            else -> Unit
        }
    }
    // endregion
}
