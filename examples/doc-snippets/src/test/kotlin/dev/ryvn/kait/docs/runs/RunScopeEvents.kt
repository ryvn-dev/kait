@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.runs

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.runScope
import kotlinx.coroutines.flow.toList

suspend fun draftWithEvents(agent: SimpleAgent, send: suspend (AgentEvent) -> Unit): String {
    // region scope-events
    return agent.runScope(events = { event -> send(event) }) {
        model.stream(ModelPortRequest(listOf(Message.User("Draft a launch note."))))
            .toList()
            .joinToString("") { it.textDelta }
    }
    // endregion
}
