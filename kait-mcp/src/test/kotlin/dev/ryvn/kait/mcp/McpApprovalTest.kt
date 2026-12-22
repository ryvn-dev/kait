package dev.ryvn.kait.mcp

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

/** `approval` of `mcpTools` and `pinnedMcpTools`: a person approves the calls of an imported write. */
@OptIn(ExperimentalKaitApi::class)
class McpApprovalTest {
    private class RecordingCaller : McpToolCaller {
        val calls = mutableListOf<Triple<String, JsonObject, String?>>()

        override suspend fun listTools(): List<McpTool> = listOf("search", "book", "note").map { name ->
            McpTool(name = name, inputSchema = ToolSchema(properties = buildJsonObject { }), description = name)
        }

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += Triple(name, arguments, idempotencyKey)
            return CallToolResult(content = listOf(TextContent("result of $name")), isError = false)
        }
    }

    private val caller = RecordingCaller()
    private val store = InMemoryExecutionStore()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val booking = buildJsonObject { put("hotel", "hotel-1") }

    private fun ToolsBuilder<String>.byManager(): ToolApproval<JsonObject, String> = requireApproval(
        principal = { _, user -> user },
        tenant = { _, _ -> "acme" },
        domainVersion = { arguments, _ -> "hotel@${arguments["hotel"]}" },
        approvers = { _, decidedBy -> decidedBy == "manager" },
        expiresIn = 30.minutes,
    )

    private fun agent(model: FakeModel, imported: List<Tool>): Agent<String> = createAgent<String> {
        this.model = model
        executionStore = store
        tools { addAll(imported) }
    }

    private suspend fun pausesThenCallsOnce(imported: List<Tool>) {
        val model = FakeModel.ofSteps(FakeStep.toolCall("book", booking), FakeStep.reply("done"))
        val paused = assertIs<Turn.AwaitingApproval>(agent(model, imported).start("book it", "alice", "r1", owner = owner))
        val pending = paused.approvals.single()
        assertEquals(booking, pending.arguments)
        assertEquals("hotel@\"hotel-1\"", pending.binding.domainVersion)
        assertEquals(emptyList(), caller.calls)

        val done = agent(model, imported).resume("r1", "alice", owner, ApprovalDecision.approve(pending.approvalId, by = "manager"))
        assertIs<Turn.Completed>(done)
        val (name, arguments, key) = caller.calls.single()
        assertEquals("book" to booking, name to arguments)
        assertTrue(key!!.startsWith("sha256:"), key)
    }

    @Test
    fun `an imported write waits for its approval and reaches the server once`() = runTest {
        pausesThenCallsOnce(
            mcpTools<String>(caller, expose = null, readOnly = setOf("search"), approval = { name -> if (name == "book") byManager() else null }) { _, _, _ ->
                ToolDecision.Allow
            },
        )
    }

    @Test
    fun `a pinned write takes an approval too`() = runTest {
        pausesThenCallsOnce(
            pinnedMcpTools<String>(caller, pins = mapOf("book" to sentKey("book")), readOnly = emptySet(), approval = { byManager() }) { _, _, _ ->
                ToolDecision.Allow
            },
        )
    }

    @Test
    fun `a write without an approval runs at once and allow still decides first`() = runTest {
        val imported = mcpTools<String>(
            caller, expose = null, readOnly = emptySet(), approval = { name -> if (name == "book") byManager() else null },
        ) { name, _, _ -> if (name == "note") ToolDecision.Allow else ToolDecision.Deny("not today") }
        val model = FakeModel.ofSteps(FakeStep.toolCall("note"), FakeStep.toolCall("book", booking), FakeStep.reply("done"))

        assertIs<Turn.Completed>(agent(model, imported).start("note it", "alice", "r1", owner = owner))
        assertEquals(listOf("note"), caller.calls.map { it.first })
    }

    @Test
    fun `an approval for a tool imported as a read refuses the import`() = runTest {
        val error = assertFailsWith<KaitConfigurationException> {
            mcpTools<String>(caller, expose = null, readOnly = setOf("search"), approval = { byManager() }) { _, _, _ -> ToolDecision.Allow }
        }
        assertEquals("KAIT-E211", error.code)
        assertTrue("'search'" in error.message!! && "readOnly" in error.message!!, error.message)
    }
}
