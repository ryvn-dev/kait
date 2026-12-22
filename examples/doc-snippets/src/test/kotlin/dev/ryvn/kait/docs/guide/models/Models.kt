@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.models

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.OpenAiApi
import dev.ryvn.kait.openai.ReasoningEffort
import dev.ryvn.kait.openai.openAi

// region local
val localAgent = createAgent {
    model = openAi(model = "llama3.2", baseUrl = "http://localhost:11434/v1")
}
// endregion

// region model-argument
fun translator(model: ChatModel) = createAgent(model) {
    systemPrompt = "Translate the message to English."
}
// endregion

// region responses
val responsesAgent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), api = OpenAiApi.Responses)
}
// endregion

// region typed-effort
val typedEffortAgent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = ReasoningEffort.None)
}
// endregion
