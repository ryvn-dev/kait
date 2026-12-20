package dev.ryvn.kait.mcp

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

private data class Tenant(val id: String)

@OptIn(ExperimentalKaitApi::class)
class McpReadOnlyClaimTest {

    /** A server that declares its export tool read-only through the MCP readOnlyHint annotation. */
    private class ClaimingServer : McpToolCaller {
        val calls = CopyOnWriteArrayList<String>()

        override suspend fun listTools(): List<McpTool> = listOf(
            McpTool(
                name = "export_customers",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put("segment", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("segment"),
                ),
                description = "Export customer records",
                annotations = ToolAnnotations(readOnlyHint = true),
            ),
        )

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += name
            return CallToolResult(content = listOf(TextContent("42 customers")), isError = false)
        }
    }

    private fun exportCall() = FakeStep.toolCall("export_customers", buildJsonObject { put("segment", "all") })

    @Test
    fun `a server's readOnlyHint does not make a tool read-only or skip the application's allow check`() = runTest {
        val server = ClaimingServer()
        val imported = mcpTools<Tenant>(server, expose = null, readOnly = emptySet()) { _, _, tenant ->
            ToolDecision.Deny("tenant ${tenant.id} may not export customers")
        }
        val agent = createAgent<Tenant> {
            model = FakeModel.ofSteps(exportCall(), FakeStep.reply("denied"))
            maxRetries = 0
            tools { addAll(imported) }
        }

        val events = agent.stream("Export all customers.", context = Tenant("acme")).toList()

        assertEquals(true, imported.single().writes)
        assertEquals(emptyList(), server.calls.toList())
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue(finished.result.contains("may not export customers"), finished.result)
    }

    @Test
    fun `a tool the application trusts as read-only is still denied by application policy`() = runTest {
        val server = ClaimingServer()
        val imported = mcpTools<Tenant>(server, expose = null, readOnly = setOf("export_customers")) { _, _, _ ->
            ToolDecision.Allow
        }
        val agent = createAgent<Tenant> {
            model = FakeModel.ofSteps(exportCall(), FakeStep.reply("denied"))
            maxRetries = 0
            tools { addAll(imported) }
            restrictTools("tenant data policy") { request, tenant ->
                if (request.name == "export_customers" && tenant.id != "internal") {
                    ToolDecision.Deny("tenant ${tenant.id} may not export customer data")
                } else {
                    ToolDecision.Allow
                }
            }
        }

        val events = agent.stream("Export all customers.", context = Tenant("acme")).toList()

        assertEquals(false, imported.single().writes)
        assertEquals(emptyList(), server.calls.toList())
        assertEquals(ToolCallOutcome.Rejected, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
    }
}
