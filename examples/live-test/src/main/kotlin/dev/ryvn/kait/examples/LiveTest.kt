package dev.ryvn.kait.examples

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.OpenAiApi
import dev.ryvn.kait.openai.openAi
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.system.exitProcess

@Serializable
data class WeatherInput(val city: String)

@Serializable
data class Sentiment(val label: String, val score: Double)

fun main() = runBlocking {
    val steps = stepsIn(System.getenv("KAIT_LIVE_STEPS"))
    val apiKey = ApiKey.fromEnv() ?: error("OPENAI_API_KEY is not set.")
    val modelId = System.getenv("KAIT_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna"
    val baseUrl = System.getenv("OPENAI_BASE_URL")?.takeIf { it.isNotBlank() }
        ?: "https://api.openai.com/v1"
    val proxy = (System.getenv("HTTPS_PROXY") ?: System.getenv("https_proxy"))
        ?.takeIf { it.isNotBlank() }
    val api = when (System.getenv("KAIT_API")?.trim()?.lowercase()) {
        null, "", "chat", "chat_completions", "chat-completions" ->
            OpenAiApi.ChatCompletions
        "responses" -> OpenAiApi.Responses
        else -> error(
            "KAIT_API must be 'chat' or 'responses', " +
                "got '${System.getenv("KAIT_API")}'.",
        )
    }

    val httpClient = HttpClient(CIO) {
        expectSuccess = false
        if (proxy != null) {
            engine {
                this.proxy = ProxyBuilder.http(Url(proxy))
            }
        }
    }

    val model = openAi(
        model = modelId,
        apiKey = apiKey,
        baseUrl = baseUrl,
        api = api,
        reasoningEffort = "none", // gpt-6-luna requires this for function calling

        httpClient = httpClient,
    )

    println("Model: $modelId")
    println("API: $api")
    println("Base URL: $baseUrl")
    println("Proxy: ${if (proxy != null) "configured" else "none"}")
    println("Steps: ${steps.sorted().joinToString()}")
    println()

    val agent = createAgent {
        this.model = model
        systemPrompt = "You are a helpful assistant. Be concise."
        tools {
            readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                "Sunny, 28°C in ${input.city} (fake data)"
            }
        }
    }

    if (1 in steps) {
        println("== 1. Simple invoke ==")
        val simple = agent.invoke("Explain Kotlin coroutines in one sentence.")
        println(simple.text)
        println("usage: ${simple.usage}, finish: ${simple.finishReason}")
        println()
    }

    if (2 in steps) {
        println("== 2. Streaming ==")
        agent.stream("Write a haiku about Kotlin.").collect { event ->
            when (event) {
                is AgentEvent.Token -> print(event.text)
                is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
                is AgentEvent.ToolFinished -> println("[tool result: ${event.result}]")
                is AgentEvent.Completed ->
                    println("\nusage: ${event.usage}, finish: ${event.finishReason}")
                else -> Unit
            }
        }
        println()
    }

    if (3 in steps) {
        println("== 3. Tool calling ==")
        val weather = agent.invoke("What's the weather in Taipei right now?")
        println(weather.text)
        println("usage: ${weather.usage}, finish: ${weather.finishReason}")
        println()
    }

    if (4 in steps) {
        println("== 4. Structured output ==")
        val sentiment = agent.invoke<Sentiment>(
            "Classify the sentiment of: 'Kotlin makes me happy'. " +
                "label is one of positive/negative/neutral, score is 0.0 to 1.0.",
        )
        println(sentiment)
        println()
    }

    val ends = fileSteps().filterKeys { it in steps }.map { (number, step) ->
        println("== $number. ${step.title} ==")
        runFileStep(agent, step).also { println() }
    }

    httpClient.close()
    fun count(end: FileStepEnd): Int = ends.count { it == end }
    println(
        "Live test finished. Steps with a file: ${count(FileStepEnd.Ok)} ok, ${count(FileStepEnd.Mismatch)} mismatched, " +
            "${count(FileStepEnd.Failed)} failed, ${count(FileStepEnd.Skipped)} skipped.",
    )
    if (ends.any { it == FileStepEnd.Mismatch || it == FileStepEnd.Failed }) exitProcess(1)
}
