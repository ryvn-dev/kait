package dev.ryvn.kait.docs.readme.writetool

import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

@Serializable
data class CreateOrder(val storeId: String, val totalUsd: Int)

data class ConfirmedOrder(val intentId: String, val storeId: String, val totalUsd: Int)

data class Caller(val confirmed: ConfirmedOrder?)

class Orders {
    fun createOnce(order: CreateOrder, key: String): String =
        "created ${order.storeId} ($key)"
}

val orders = Orders()

val agent = createAgent<Caller> {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        writeTool<CreateOrder>(
            "purchase_create", "Create a purchase order",
            allow = { input, caller ->
                val confirmed = caller.confirmed
                when {
                    confirmed == null -> ToolDecision.Deny("order needs user confirmation")
                    input.storeId != confirmed.storeId || input.totalUsd != confirmed.totalUsd ->
                        ToolDecision.Deny("order differs from what the user confirmed")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
        ) { input, _, key -> orders.createOnce(input, key) }
    }
}
