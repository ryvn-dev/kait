package dev.ryvn.kait.docs.readme.memory

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi

// region memory-agent
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
}
// endregion

suspend fun remember(): String {
    // region memory-invoke
    agent.invoke("My name is Ryvn.", conversationId = "user-42")
    val result = agent.invoke("What's my name?", conversationId = "user-42") // remembers
    // endregion
    return result.text
}
