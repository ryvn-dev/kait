package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.docs.readme.approval.Staff
import dev.ryvn.kait.mcp.mcpTools
import io.modelcontextprotocol.kotlin.sdk.client.Client
import kotlin.time.Duration.Companion.minutes

// region approved-mcp-tools
@OptIn(ExperimentalKaitApi::class)
suspend fun approvedBookingTools(client: Client): List<Tool> = mcpTools<Staff>(
    client,
    readOnly = setOf("search_hotels"),
    approval = { toolName ->
        if (toolName != "create_booking") null else requireApproval(
            principal = { _, staff -> staff.user },
            tenant = { _, _ -> "acme" },
            domainVersion = { arguments, _ -> "hotel@${arguments["hotelId"]}" },
            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
            expiresIn = 30.minutes,
        )
    },
) { name, _, _ -> if (name == "create_booking") ToolDecision.Allow else ToolDecision.Deny("not offered: $name") }
// endregion
