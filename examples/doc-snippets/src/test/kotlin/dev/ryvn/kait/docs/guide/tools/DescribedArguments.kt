@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.Serializable

// region described-arguments
@Serializable
data class SearchFlights(
    @Description("Three-letter IATA code of the departure airport, such as OSL.") val from: String,
    @Description("Local departure date, YYYY-MM-DD.") val day: String,
    val passengers: Int = 1,
)
// endregion
