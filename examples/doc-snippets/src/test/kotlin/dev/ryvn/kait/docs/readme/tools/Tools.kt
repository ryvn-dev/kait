package dev.ryvn.kait.docs.readme.tools

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

private val weatherService = object {
    fun current(city: String): String = "Sunny in $city"
}

// region weather-tool
@Serializable
data class WeatherInput(val city: String)

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    systemPrompt = "You are a helpful assistant."

    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            weatherService.current(input.city)
        }
    }
}
// endregion

suspend fun askWeather(): String {
    // region weather-invoke
    val result = agent.invoke("What's the weather in Taipei?")
    // Kait calls get_weather, feeds the result back to the model,
    // and returns the final answer.
    // endregion
    return result.text
}
