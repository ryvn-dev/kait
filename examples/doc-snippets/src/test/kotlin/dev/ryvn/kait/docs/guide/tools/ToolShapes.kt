@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import java.time.Instant

private val weatherService = object {
    fun current(city: String): String = "Sunny in $city"
}

// region shapes
@Serializable
data class City(val name: String)

@Serializable
data class Forecast(val city: String, val summary: String, val highCelsius: Int)

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        readTool("clock", "Current time in UTC") { -> Instant.now().toString() }
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
        readTool<City, Forecast>("forecast", "Tomorrow's forecast for a city") { city ->
            Forecast(city.name, "light rain", highCelsius = 14)
        }
    }
}
// endregion

// region on-tool-error
val watchedAgent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        readTool<City>("weather", "Current weather in a city") { city -> weatherService.current(city.name) }
    }
    onToolError = { toolName, error -> System.err.println("Tool $toolName failed: $error") }
}
// endregion

suspend fun printFailedTools() {
    // region failed-tool-events
    agent.stream("What is the weather in Oslo?").collect { event ->
        if (event is AgentEvent.ToolFinished && event.isError) println("${event.name} failed: ${event.result}")
    }
    // endregion
}
