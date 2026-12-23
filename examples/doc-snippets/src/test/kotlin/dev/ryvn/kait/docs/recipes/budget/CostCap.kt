package dev.ryvn.kait.docs.recipes.budget

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class Topic(val words: String)

fun researchAgent(model: ChatModel) = createAgent(model) {
    systemPrompt = "Look things up before you answer."
    maxSteps = 5
    middleware {
        use(budgetMiddleware(
            maxCost = 0.05,
            // What your provider asks for your model, per million tokens.
            pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.60),
        ))
    }
    tools {
        readTool<Topic>("look_up", "Notes about a topic") { "No notes on ${it.words}." }
    }
}

suspend fun main() {
    val agent = researchAgent(openAi("gpt-6-luna", reasoningEffort = "none"))
    try {
        println(agent.invoke("What do we know about lamps?").text)
    } catch (stopped: BudgetExceededException) {
        println("Stopped: ${stopped.message}")
    }
}
