package dev.ryvn.kait.docs.readme.mcp

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client

// region mcp-import
@OptIn(ExperimentalKaitApi::class)
suspend fun bookingAgent(client: Client, model: ChatModel): Agent<Unit> {
    val imported = mcpTools<Unit>(
        client,
        expose = setOf("search_hotels", "create_booking"),
        readOnly = setOf("search_hotels"),
    ) { name, arguments, _ -> ToolDecision.Deny("confirm first: $name") }
    return createAgent {
        this.model = model
        tools { addAll(imported) }
    }
}
// endregion
