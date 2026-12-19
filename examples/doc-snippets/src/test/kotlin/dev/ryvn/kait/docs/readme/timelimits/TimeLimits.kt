package dev.ryvn.kait.docs.readme.timelimits

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlin.time.Duration.Companion.seconds

// region time-limits
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    timeout = 60.seconds
    modelCallTimeout = 20.seconds
}
// endregion
