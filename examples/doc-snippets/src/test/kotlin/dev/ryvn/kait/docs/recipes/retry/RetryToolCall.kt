package dev.ryvn.kait.docs.recipes.retry

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import java.io.IOException

@Serializable
data class StockQuery(val sku: String)

fun stockAgent(model: ChatModel, stock: suspend (String) -> Int) = createAgent(model) {
    systemPrompt = "Answer questions about our stock."
    tools {
        readTool<StockQuery>(
            "check_stock",
            "How many of a product are in stock",
            retry = ToolRetryPolicy.Transient(maxAttempts = 3),
        ) { query -> "${stock(query.sku)} in stock" }
    }
}

suspend fun main() {
    var calls = 0
    val agent = stockAgent(openAi("gpt-6-luna", reasoningEffort = "none")) { sku ->
        // Stands for your warehouse, which is down for the first two calls.
        if (++calls < 3) throw IOException("no answer about $sku")
        12
    }
    println(agent.invoke("How many of lamp-7 do we have?").text)
}
