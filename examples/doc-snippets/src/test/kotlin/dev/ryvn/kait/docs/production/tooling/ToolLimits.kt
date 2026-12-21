package dev.ryvn.kait.docs.production.tooling

import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.toolOutputLimitMiddleware
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

@Serializable
data class OrderQuery(val customerId: String)

@Serializable
data class RefundInput(val orderId: String)

private val orders = object {
    fun search(customerId: String): String = "orders of $customerId"
}

private val refundPolicy = object {
    fun allows(input: RefundInput): Boolean = input.orderId.startsWith("small-")
}

private val payments = object {
    fun refund(orderId: String, idempotencyKey: String): String = "refunded $orderId ($idempotencyKey)"
}

// region tool-limits
val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    tools {
        readTool<OrderQuery>("search_orders", "Search a customer's orders") { input, _ ->
            orders.search(input.customerId)
        }
        writeTool<RefundInput>(
            "issue_refund",
            "Refund an order",
            allow = { input, _ ->
                if (refundPolicy.allows(input)) ToolDecision.Allow
                else ToolDecision.Deny("refunds over the limit need a human")
            },
            idempotencyKey = { input, _ -> "refund:${input.orderId}" },
        ) { input, _, key -> payments.refund(input.orderId, key) }
    }

    middleware {
        use(toolTimeoutMiddleware(10.seconds, perTool = mapOf("search_orders" to 30.seconds)))
        use(toolOutputLimitMiddleware(maxChars = 8_000))
    }
}
// endregion
