package dev.ryvn.kait.docs.readme.quickstart

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

val agent = createAgent {
    model = openAi(
        model = "gpt-6-luna",
        apiKey = System.getenv("OPENAI_API_KEY"),
    )
    systemPrompt = "You are a helpful assistant."
}

suspend fun main() {
    val result = agent.invoke("Explain coroutines in one sentence.")
    println(result.text)
}
