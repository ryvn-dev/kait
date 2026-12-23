@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.Serializable

interface OrderBook {
    suspend fun find(id: String, customer: String): String?

    suspend fun cancel(id: String, customer: String, key: String): String
}

// region order-tools
@Serializable
class OrderId(val id: String)

class Customer(val id: String)

fun ToolsBuilder<Customer>.orderTools(orders: OrderBook, approval: ToolApproval<OrderId, Customer>? = null) {
    readTool<OrderId>("find_order", "Find an order of the customer by its id") { order, customer ->
        orders.find(order.id, customer.id) ?: "This customer has no such order."
    }
    writeTool<OrderId>(
        "cancel_order", "Cancel an order of the customer",
        allow = { order, customer ->
            if (orders.find(order.id, customer.id) != null) ToolDecision.Allow else ToolDecision.Deny("not your order")
        },
        idempotencyKey = { order, _ -> "cancel:${order.id}" },
        approval = approval,
    ) { order, customer, key -> orders.cancel(order.id, customer.id, key) }
}

fun orderToolsContract(): ToolContract = ToolContract(
    module = "order-tools",
    reads = listOf("find_order"),
    writes = listOf("cancel_order"),
    guarantees = listOf("An order of another customer is never shown or cancelled."),
    notGuaranteed = listOf("That a cancelled order is refunded."),
)
// endregion
