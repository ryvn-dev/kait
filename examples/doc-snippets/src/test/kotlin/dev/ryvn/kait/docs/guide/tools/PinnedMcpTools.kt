package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.mcp.pinnedMcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client

// region pinned-mcp-tools
@OptIn(ExperimentalKaitApi::class)
suspend fun reviewedBookingTools(client: Client): List<Tool> = pinnedMcpTools<Unit>(
    client,
    pins = mapOf(
        // "Search hotels by city and dates."
        "search_hotels" to "sha256:7b8c6e897d2080170a5659627bf8005077d9d2c127cd31c7fe5935a2452c1ed6",
        // "Book a room for the given guest and dates."
        "create_booking" to "sha256:4c674e23fdd7205faf405ca46dbcef23595ec20031d812b6f98ec69ab44869da",
    ),
    readOnly = setOf("search_hotels"),
) { name, _, _ -> ToolDecision.Deny("confirm first: $name") }
// endregion
