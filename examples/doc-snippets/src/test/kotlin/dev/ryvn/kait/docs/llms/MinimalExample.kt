package dev.ryvn.kait.docs.llms

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

suspend fun main() {
    val agent = createAgent {
        model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
        systemPrompt = "You are a helpful assistant."
    }
    println(agent.invoke("Explain coroutines in one sentence.").text)
}
