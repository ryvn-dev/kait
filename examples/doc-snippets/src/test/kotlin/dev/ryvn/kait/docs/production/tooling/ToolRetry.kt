package dev.ryvn.kait.docs.production.tooling

import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class StockQuery(val sku: String)

@Serializable
data class ChargeInput(val orderId: String, val cents: Long)

private val warehouse = object {
    fun stock(sku: String): String = "12 of $sku in stock"
}

private val cards = object {
    fun charge(orderId: String, cents: Long, key: String): String = "charged $cents for $orderId under $key"
}

// region tool-retry
val retryingAgent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        readTool<StockQuery>(
            "check_stock",
            "Check stock for a product",
            retry = ToolRetryPolicy.Transient(maxAttempts = 3),
        ) { input -> warehouse.stock(input.sku) }
        writeTool<ChargeInput>(
            "charge_card",
            "Charge the customer's card for an order",
            allow = { input, _ ->
                if (input.cents <= 5_000) ToolDecision.Allow
                else ToolDecision.Deny("charges over 50.00 need a human")
            },
            idempotencyKey = { input, _ -> "charge-${input.orderId}" },
            retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 500.milliseconds),
        ) { input, _, key -> cards.charge(input.orderId, input.cents, key) }
    }
}
// endregion
