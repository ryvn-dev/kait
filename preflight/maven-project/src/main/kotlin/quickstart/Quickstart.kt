package quickstart

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.ChatToolStartedEvent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.OpenAiChatModel
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.JsonObject

fun toolArguments(event: ChatToolStartedEvent): JsonObject? = event.arguments

suspend fun main() {
    val agent = createAgent {
        model = FakeModel.scripted("Coroutines are lightweight, structured concurrency for Kotlin.")
        systemPrompt = "You are a helpful assistant."
    }
    val result = agent.invoke("Explain coroutines in one sentence.")
    OpenAiChatModel(apiKey = ApiKey("test-key"), model = "gpt-test").close()
    println("Kait quickstart built by Maven, Java ${Runtime.version().feature()}: ${result.text}")
}
