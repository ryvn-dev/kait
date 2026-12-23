package dev.ryvn.kait.docs.recipes.ollama

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

fun localAgent(baseUrl: String = "http://localhost:11434/v1") = createAgent {
    model = openAi(model = "llama3.2", baseUrl = baseUrl)
    systemPrompt = "Answer in one sentence."
}

suspend fun main() {
    println(localAgent().invoke("What is a coroutine?").text)
}
