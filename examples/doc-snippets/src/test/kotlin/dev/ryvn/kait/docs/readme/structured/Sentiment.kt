package dev.ryvn.kait.docs.readme.structured

import dev.ryvn.kait.SimpleAgent
import kotlinx.serialization.Serializable

// region sentiment-type
@Serializable
data class Sentiment(val label: String, val score: Double)
// endregion

suspend fun classify(agent: SimpleAgent) {
    // region sentiment-invoke
    val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
    println(sentiment.label) // "positive"
    // endregion
}
