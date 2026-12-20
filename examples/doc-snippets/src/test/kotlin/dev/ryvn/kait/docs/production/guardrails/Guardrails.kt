package dev.ryvn.kait.docs.production.guardrails

import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.GuardrailResult
import dev.ryvn.kait.middleware.inputGuardrailMiddleware
import dev.ryvn.kait.middleware.outputGuardrailMiddleware
import dev.ryvn.kait.openai.openAi

// region guardrails
val agent = createAgent {
    model = openAi(apiKey = System.getenv("OPENAI_API_KEY"), model = "gpt-6-luna")
    systemPrompt = "You are a helpful assistant."

    middleware {
        use(budgetMiddleware(
            maxTokens = 50_000,
            maxCost = 0.25,
            pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.60),
        ))
        use(inputGuardrailMiddleware("no-credentials") { text ->
            if ("password" in text.lowercase()) GuardrailResult.Tripwire("message contains a credential")
            else GuardrailResult.Pass
        })
        use(outputGuardrailMiddleware("no-internal-hosts") { text ->
            if ("corp.internal" in text) GuardrailResult.Tripwire("answer names an internal host")
            else GuardrailResult.Pass
        })
    }
}
// endregion
