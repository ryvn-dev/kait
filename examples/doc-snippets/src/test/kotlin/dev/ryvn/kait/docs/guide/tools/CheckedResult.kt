@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.core.createAgent
import kotlinx.serialization.json.Json

fun checkedForecasts(chatModel: ChatModel, forecastFor: (String) -> Forecast): SimpleAgent = createAgent {
    model = chatModel
    // region checked-result
    tools {
        readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city -> forecastFor(city.name) }
    }
    middleware {
        wrapToolCall { request, handler ->
            val result = handler(request)
            if (request.name != "forecast" || result.isError) return@wrapToolCall result
            val forecast = Json.decodeFromString<Forecast>(result.text)
            if (forecast.highCelsius in -60..60) {
                result
            } else {
                ToolResult(result.toolCallId, "Error: the forecast is not plausible. Say that there is none.", isError = true)
            }
        }
    }
    // endregion
}
