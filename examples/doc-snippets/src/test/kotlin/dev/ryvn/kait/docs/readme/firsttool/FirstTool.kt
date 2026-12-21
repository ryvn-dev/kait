package dev.ryvn.kait.docs.readme.firsttool

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class City(val name: String)

suspend fun main() {
    val agent = createAgent {
        model = openAi(
            model = "gpt-6-luna",
            apiKey = System.getenv("OPENAI_API_KEY"),
            reasoningEffort = "none",
        )
        tools {
            readTool<City>("weather", "Current weather in a city") { city ->
                "Sunny, 21 °C in ${city.name}"
            }
        }
    }
    println(agent.invoke("What is the weather in Oslo?").text)
}
