package dev.ryvn.kait.docs.production.summary

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.openai.openAi

// region summarizer
val summarizer = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")

val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    checkpointer = InMemoryCheckpointer()
    middleware {
        use(summarizationMiddleware(summarizer, triggerTokens = 60_000))
    }
}
// endregion
