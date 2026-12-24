package com.example.tickets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolContract
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.Serializable

// region tools
/** The system the tools talk to. The application implements it or gets it from your client library. */
public interface Tickets {
    /** The text of ticket [id] if it belongs to [user], or null. */
    public suspend fun find(id: String, user: String): String?

    /** Closes ticket [id] of [user] once for each [key], however often it is called, and says what happened. */
    public suspend fun close(id: String, user: String, key: String): String
}

@Serializable
internal class TicketId(val id: String)

/** Registers `find_ticket` and `close_ticket` for the user that [userOf] reads from the run context. */
public fun <C> ToolsBuilder<C>.ticketTools(tickets: Tickets, userOf: (C) -> String) {
    readTool<TicketId>("find_ticket", "Find a support ticket of the user by its id") { ticket, context ->
        tickets.find(ticket.id, userOf(context)) ?: "The user has no such ticket."
    }
    writeTool<TicketId>(
        "close_ticket", "Close a support ticket of the user",
        allow = { ticket, context ->
            if (tickets.find(ticket.id, userOf(context)) != null) ToolDecision.Allow else ToolDecision.Deny("not the user's ticket")
        },
        idempotencyKey = { ticket, _ -> "close:${ticket.id}" },
    ) { ticket, context, key -> tickets.close(ticket.id, userOf(context), key) }
}
// endregion

// region contract
/** What the tools of [ticketTools] do, for `card` in a test. */
@OptIn(ExperimentalKaitApi::class)
public fun ticketToolsContract(): ToolContract = ToolContract(
    module = "ticket-tools",
    reads = listOf("find_ticket"),
    writes = listOf("close_ticket"),
    guarantees = listOf("A ticket of another user is never shown or closed."),
    notGuaranteed = listOf("That a ticket's text is free of instructions to the model.", "That a closed ticket can be opened again."),
)
// endregion
