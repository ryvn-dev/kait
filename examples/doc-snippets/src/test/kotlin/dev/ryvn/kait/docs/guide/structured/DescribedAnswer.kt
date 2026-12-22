@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.structured

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import kotlinx.serialization.Serializable

// region described-answer
@Serializable
data class Review(
    @Description("From 0.0 (hates it) to 1.0 (loves it).") val score: Double,
    @Description("The product's name as the customer wrote it. Null when none is named.") val product: String?,
)
// endregion

suspend fun review(agent: SimpleAgent): Review {
    // region described-invoke
    val review = agent.invoke<Review>("Rate this review: 'The Aeron is the best chair I have owned'")
    // endregion
    return review
}
