package dev.ryvn.kait.docs.production.limits

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.ZoneOffset

data class User(val customerId: String)

@Serializable
data class Refund(val id: String, val cents: Long)

class Bank {
    fun refund(id: String, cents: Long, idempotencyKey: String): String = "refunded $cents for $id ($idempotencyKey)"
}

// region daily-limits
@OptIn(ExperimentalKaitApi::class)
fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<User>(model) {
    fun today() = LocalDate.now(ZoneOffset.UTC)
    executionStore = store
    tools {
        writeTool<Refund>(
            "refund", "Refunds an order.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> refund.id },
            limits = listOf(
                limitTotal(
                    max = 100_00,
                    key = { _, user -> "refund-cents/${user.customerId}/${today()}" },
                    amount = { refund, _ -> refund.cents },
                    because = "At most 100.00 is refunded to a customer in a day. Offer a voucher for the rest.",
                ),
            ),
        ) { refund, _, key -> bank.refund(refund.id, refund.cents, key) }
    }
    middleware {
        use(budgetMiddleware(maxTokens = 2_000_000, key = { user -> "tokens/${user.customerId}/${today()}" }))
    }
}
// endregion
