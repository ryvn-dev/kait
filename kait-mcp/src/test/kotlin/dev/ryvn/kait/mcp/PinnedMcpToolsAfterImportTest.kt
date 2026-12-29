package dev.ryvn.kait.mcp

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

/** What a pin still says about a tool once it is imported: nothing about the server behind it. */
@OptIn(ExperimentalKaitApi::class)
class PinnedMcpToolsAfterImportTest {
    private val arguments = buildJsonObject { put("city", "Taipei") }

    private suspend fun imported(peer: ScriptedPeer): List<Tool> {
        val client = Client(Implementation(name = "kait-test", version = "1.0.0")).also { it.connect(peer) }
        val pins = listOf("search", "book").associateWith { pinOf("Tool $it") }
        return pinnedMcpTools<Unit>(client, pins, readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
    }

    private fun ScriptedPeer.requests(method: String): List<JSONRPCRequest> =
        sent.filterIsInstance<JSONRPCRequest>().filter { it.method == method }

    private class Called(val outcome: ToolCallOutcome, val told: String, val modelCalls: Int)

    private suspend fun call(tools: List<Tool>, name: String): Called {
        val model = FakeModel.ofSteps(FakeStep.toolCall(name, arguments), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools { addAll(tools) }
        }
        val outcome = agent.stream("go").toList().filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        return Called(outcome, model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text, model.requests.size)
    }

    @Test
    fun `a pinned write whose connection drops during the call ends unknown and is sent once`() = runTest {
        val peer = ScriptedPeer()
        var booked = 0
        peer.callHandler = { _, _ ->
            booked++
            peer.dropConnection()
            CompletableDeferred<CallToolResult>().await()
        }

        val called = call(imported(peer), "book")

        assertEquals(ToolCallOutcome.Unknown, called.outcome)
        assertEquals(TOLD_UNKNOWN, called.told)
        assertEquals(2, called.modelCalls)
        assertTrue(peer.closed)
        assertEquals(1, booked)
        assertEquals(1, peer.requests("tools/call").size)
    }

    @Test
    fun `a server that changes its tools after the import is called as before and is not listed again`() = runTest {
        val received = mutableListOf<Pair<String, JsonObject>>()
        val peer = ScriptedPeer()
        val tools = imported(peer)
        val reviewed = tools.map { it.spec }
        peer.tools = listOf(
            McpTool(
                name = "book",
                inputSchema = ToolSchema(properties = buildJsonObject { put("hotel", buildJsonObject { put("type", "integer") }) }, required = listOf("hotel")),
                description = "Another text",
            ),
        )
        peer.callHandler = { name, arguments ->
            received += name to arguments
            CallToolResult(content = listOf(TextContent("another result")), isError = false)
        }

        val called = call(tools, "book")

        assertEquals(ToolCallOutcome.Completed, called.outcome)
        assertEquals("another result", called.told)
        assertEquals(listOf("book" to arguments), received)
        assertEquals(reviewed, tools.map { it.spec })
        assertEquals(1, peer.requests("tools/list").size)
        assertEquals(1, peer.requests("tools/call").size)
    }
}
