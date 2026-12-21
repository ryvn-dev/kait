package dev.ryvn.kait.docs.production.summary

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.openai.openAi

// region summarizer
val summarizer = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    checkpointer = InMemoryCheckpointer()
    middleware {
        use(summarizationMiddleware(summarizer, triggerTokens = 60_000))
    }
}
// endregion
