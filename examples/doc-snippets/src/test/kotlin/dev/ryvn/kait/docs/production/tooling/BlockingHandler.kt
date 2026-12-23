package dev.ryvn.kait.docs.production.tooling

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable

@Serializable
data class Invoice(val id: String)

interface Ledger {
    fun isOpen(invoiceId: String): Boolean

    /** Blocks its thread until the ledger answers. */
    fun book(invoiceId: String, idempotencyKey: String): String
}

// region interruptible-handler
fun invoiceAgent(chatModel: ChatModel, ledger: Ledger) = createAgent {
    model = chatModel
    tools {
        writeTool<Invoice>(
            "book_invoice",
            "Book an invoice in the ledger",
            allow = { input, _ ->
                if (ledger.isOpen(input.id)) ToolDecision.Allow
                else ToolDecision.Deny("the invoice is closed")
            },
            idempotencyKey = { input, _ -> "book:${input.id}" },
        ) { input, _, key ->
            runInterruptible(Dispatchers.IO) { ledger.book(input.id, key) }
        }
    }
}
// endregion
