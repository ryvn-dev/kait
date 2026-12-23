package dev.ryvn.kait.examples.testing

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class StockQuery(val sku: String)

class Inventory(private val units: Map<String, Int>) {
    fun unitsInStock(sku: String): Int? = units[sku]
}

fun stockAgent(chatModel: ChatModel, inventory: Inventory): SimpleAgent = createAgent {
    model = chatModel
    systemPrompt = "You answer warehouse stock questions. Always use check_stock; never guess numbers."
    tools {
        readTool<StockQuery>("check_stock", "Units in stock for a SKU") { input ->
            val units = inventory.unitsInStock(input.sku) ?: throw ToolException("check_stock", "Unknown SKU ${input.sku}")
            "$units units of ${input.sku} in stock"
        }
    }
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return FakeModel.ofSteps(
        FakeStep.toolCall("check_stock", buildJsonObject { put("sku", "KB-001") }),
        FakeStep.reply("We have 12 KB-001 keyboards in stock."),
    )
}

suspend fun main() {
    val agent = stockAgent(modelFromEnvironment(), Inventory(mapOf("KB-001" to 12, "MS-002" to 0)))
    agent.stream("How many KB-001 keyboards do we have?").collect { event ->
        when (event) {
            is AgentEvent.Token -> print(event.text)
            is AgentEvent.ToolStarted -> println("[calling ${event.name} ${event.arguments}]")
            is AgentEvent.ToolFinished -> println("[${event.name} returned: ${event.result}]")
            is AgentEvent.Completed -> println()
            else -> Unit
        }
    }
}
