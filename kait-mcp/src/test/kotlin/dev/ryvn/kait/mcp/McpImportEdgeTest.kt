package dev.ryvn.kait.mcp

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

@OptIn(ExperimentalKaitApi::class)
class McpImportEdgeTest {
    private class ScriptedCaller(
        private val tools: List<McpTool>,
        private val result: CallToolResult = CallToolResult(
            content = listOf(TextContent("ok")),
            isError = false,
        ),
    ) : McpToolCaller {
        val calls = mutableListOf<String>()

        override suspend fun listTools(): List<McpTool> = tools

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += name
            return result
        }
    }

    private fun remote(name: String): McpTool = McpTool(
        name = name,
        inputSchema = ToolSchema(properties = buildJsonObject { }),
        description = "Tool $name",
    )

    @Test
    fun `expose naming a tool the server does not offer fails listing what exists`() = runTest {
        val caller = ScriptedCaller(listOf(remote("search")))

        val error = assertFailsWith<IllegalArgumentException> {
            mcpTools<Unit>(caller, expose = setOf("missing"), readOnly = emptySet()) { _, _, _ ->
                ToolDecision.Deny("unused")
            }
        }

        assertTrue(error.message!!.contains("missing"), error.message)
        assertTrue(error.message!!.contains("search"), error.message)
    }

    @Test
    fun `duplicate remote tool names fail at import instead of shadowing`() = runTest {
        val caller = ScriptedCaller(listOf(remote("search"), remote("search")))

        val error = assertFailsWith<KaitConfigurationException> {
            mcpTools<Unit>(caller, expose = null, readOnly = setOf("search")) { _, _, _ ->
                ToolDecision.Deny("unused")
            }
        }
        assertEquals("KAIT-E216", error.code)
        assertTrue(error.message!!.contains("'search'"), error.message)
    }

    @Test
    fun `a remote name with spaces fails at import with KAIT-E213`() = runTest {
        val caller = ScriptedCaller(listOf(remote("search hotels!")))

        val error = assertFailsWith<KaitConfigurationException> {
            mcpTools<Unit>(
                caller,
                expose = null,
                readOnly = setOf("search hotels!"),
            ) { _, _, _ -> ToolDecision.Deny("unused") }
        }

        assertEquals("KAIT-E213", error.code)
        assertTrue(error.message!!.contains("search hotels!"), error.message)
    }

    @Test
    fun `blank remote tool name fails at import`() = runTest {
        val caller = ScriptedCaller(listOf(remote(" ")))

        val error = assertFailsWith<KaitConfigurationException> {
            mcpTools<Unit>(caller, expose = null, readOnly = setOf(" ")) { _, _, _ ->
                ToolDecision.Deny("unused")
            }
        }

        assertEquals("KAIT-E213", error.code)
    }

    @Test
    fun `structured content is used when the result has no text`() = runTest {
        val caller = ScriptedCaller(
            listOf(remote("search")),
            CallToolResult(
                content = emptyList(),
                structuredContent = buildJsonObject { put("hotel", "h1") },
                isError = false,
            ),
        )
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = setOf("search")) { _, _, _ ->
            ToolDecision.Deny("unused")
        }
        val model = FakeModel.ofSteps(FakeStep.toolCall("search"), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }

        assertEquals("done", agent.invoke("search").text)
        val toolResult = model.requests.last().messages
            .filterIsInstance<dev.ryvn.kait.Message.ToolOutput>().single()
        assertTrue(toolResult.text.contains("h1"), toolResult.text)
        assertEquals(false, toolResult.isError)
    }

    @Test
    fun `error result becomes a tool error the model sees and the run continues`() = runTest {
        val caller = ScriptedCaller(
            listOf(remote("search")),
            CallToolResult(content = listOf(TextContent("server exploded")), isError = true),
        )
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = setOf("search")) { _, _, _ ->
            ToolDecision.Deny("unused")
        }
        val model = FakeModel.ofSteps(FakeStep.toolCall("search"), FakeStep.reply("recovered"))
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }

        assertEquals("recovered", agent.invoke("search").text)
        val toolResult = model.requests.last().messages
            .filterIsInstance<dev.ryvn.kait.Message.ToolOutput>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.text.contains("server exploded"), toolResult.text)
    }

    @Test
    fun `a write the server answers with an error is failed and one whose call throws is unknown`() = runTest {
        val refused = ScriptedCaller(
            listOf(remote("book")),
            CallToolResult(content = listOf(TextContent("no rooms")), isError = true),
        )
        val lost = object : McpToolCaller {
            override suspend fun listTools(): List<McpTool> = listOf(remote("book"))

            override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult =
                throw java.io.IOException("connection reset after the request was sent")
        }
        val outcomes = listOf(refused, lost).map { caller ->
            val imported = mcpTools<Unit>(caller, expose = null, readOnly = emptySet()) { _, _, _ -> ToolDecision.Allow }
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall("book"), FakeStep.reply("done"))
                tools { addAll(imported) }
            }
            agent.stream("book").toList().filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        }

        assertEquals(listOf(ToolCallOutcome.Failed, ToolCallOutcome.Unknown), outcomes)
    }
}
