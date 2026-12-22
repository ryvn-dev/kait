package dev.ryvn.kait.docs.guide.structured

import dev.ryvn.kait.Agent
import kotlinx.serialization.Serializable

@Serializable
data class Sentiment(val label: String, val score: Double)

suspend fun classifyFor(agent: Agent<String>): Sentiment {
    // region context-order
    // agent comes from createAgent<String> { }; its context is the tenant's name
    val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'", "acme", "chat-42") { s ->
        if (s.score in 0.0..1.0) null else "score must be between 0 and 1"
    }
    // endregion
    return sentiment
}
