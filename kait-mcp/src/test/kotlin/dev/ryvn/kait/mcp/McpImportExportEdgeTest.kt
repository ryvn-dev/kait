package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalKaitApi::class)
class McpImportExportEdgeTest {

    private class Caller(
        private val tools: List<McpTool>,
        private val result: CallToolResult = CallToolResult(content = listOf(TextContent("ok")), isError = false),
    ) : McpToolCaller {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        override suspend fun listTools(): List<McpTool> = tools
        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += name to arguments
            return result
        }
    }

    private fun remote(name: String, description: String? = null, title: String? = null) = McpTool(
        name = name,
        inputSchema = ToolSchema(properties = buildJsonObject { }),
        description = description,
        title = title,
    )

    private suspend fun runImported(caller: Caller, tool: String): String {
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = setOf(tool)) { _, _, _ -> ToolDecision.Allow }
        val model = FakeModel.ofSteps(FakeStep.toolCall(tool), FakeStep.reply("done"))
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }
        agent.invoke("go")
        return model.requests.last().messages.toString()
    }

    @Test
    fun `description falls back to title then to the tool name`() = runTest {
        val caller = Caller(listOf(remote("titled", title = "A title"), remote("bare")))
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = emptySet()) { _, _, _ -> ToolDecision.Allow }
        assertEquals("A title", imported.first { it.name == "titled" }.description)
        assertEquals("bare", imported.first { it.name == "bare" }.description)
    }

    @Test
    fun `expose empty set imports nothing and unknown readOnly names are ignored`() = runTest {
        val caller = Caller(listOf(remote("search")))
        assertEquals(emptyList(), mcpTools<Unit>(caller, expose = emptySet(), readOnly = setOf("nope")) { _, _, _ -> ToolDecision.Allow })
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = setOf("nope")) { _, _, _ -> ToolDecision.Allow }
        assertEquals(true, imported.single().writes)
    }

    @Test
    fun `multiple text contents join with newlines for the model`() = runTest {
        val caller = Caller(
            listOf(remote("search")),
            CallToolResult(content = listOf(TextContent("one"), TextContent("two")), isError = false),
        )
        val feedback = runImported(caller, "search")
        assertEquals(listOf("search"), caller.calls.map { it.first })
        assertTrue("one\ntwo" in feedback, feedback)
    }

    @Test
    fun `blank error result names the tool in the feedback`() = runTest {
        val caller = Caller(
            listOf(remote("search")),
            CallToolResult(content = emptyList(), isError = true),
        )
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        val model = FakeModel.ofSteps(FakeStep.toolCall("search"), FakeStep.reply("recovered"))
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }
        assertEquals("recovered", agent.invoke("go").text)
        val feedback = model.requests.last().messages.toString()
        assertTrue("search" in feedback && "reported an error" in feedback, feedback)
    }

    @Serializable
    private data class EchoInput(val text: String = "default")

    private fun server(): Server = Server(
        Implementation(name = "echo", version = "1.0.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
        instructions = "",
    )

    private fun connection(): ClientConnection = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(ClientConnection::class.java),
    ) { _, method, _ -> if (method.name == "getSessionId") "test-session" else null } as ClientConnection

    @Test
    fun `exported read tool runs for MCP callers with null arguments`() = runTest {
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { input -> "echo ${input.text}" }
        }
        val registered = server.tools.getValue("echo")
        val result = registered.handler(connection(), CallToolRequest(CallToolRequestParams("echo", null)))
        assertEquals(false, result.isError)
        assertEquals("echo default", (result.content.single() as TextContent).text)
    }

    @Test
    fun `an exported tool says whether it only reads`() {
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { input -> input.text }
            writeTool<EchoInput>("send", "Send", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                "sent"
            }
        }
        assertEquals(mapOf("echo" to true, "send" to false), server.tools.mapValues { it.value.tool.annotations?.readOnlyHint })
    }

    @Test
    fun `exporting a tool that needs a person's approval fails at setup and exports nothing`() {
        val server = server()
        val error = assertFailsWith<KaitConfigurationException> {
            server.kaitTools(Unit) {
                readTool<EchoInput>("echo", "Echo") { input -> input.text }
                writeTool<EchoInput>(
                    "refund",
                    "Refund",
                    allow = { _, _ -> ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                    approval = requireApproval(
                        principal = { _, _ -> "alice" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "v1" },
                        approvers = { _, _ -> true },
                        expiresIn = 30.minutes,
                        onlyWhen = { _, _ -> false },
                    ),
                ) { _, _, _ -> "refunded" }
            }
        }
        assertEquals("KAIT-E135", error.code)
        assertTrue("'refund'" in error.message!!, error.message)
        assertEquals(emptySet(), server.tools.keys)
    }

    @Test
    fun `exporting a tool with a limit over every run fails at setup and exports nothing`() {
        val server = server()
        val error = assertFailsWith<KaitConfigurationException> {
            server.kaitTools(Unit) {
                readTool<EchoInput>("echo", "Echo") { input -> input.text }
                writeTool<EchoInput>(
                    "refund",
                    "Refund",
                    allow = { _, _ -> ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                    limits = listOf(limitTotal(max = 100, key = { _, _ -> "refunds/2026-12-24" }, amount = { _, _ -> 1 })),
                ) { _, _, _ -> "refunded" }
            }
        }
        assertEquals("KAIT-E248", error.code)
        assertTrue("'refund'" in error.message!!, error.message)
        assertEquals(emptySet(), server.tools.keys)
    }

    @Test
    fun `exported handler failure returns a fixed MCP error result without the exception message`() = runTest {
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { throw IllegalStateException("backend down at db-7.internal:5432") }
        }
        val registered = server.tools.getValue("echo")
        val result = registered.handler(
            connection(),
            CallToolRequest(CallToolRequestParams("echo", buildJsonObject { put("text", "x") })),
        )
        assertEquals(true, result.isError)
        val text = (result.content.single() as TextContent).text
        assertEquals("Tool 'echo' failed.", text)
        assertFalse("backend down" in text, text)
    }

    @Test
    fun `exported tool failure a Kait tool throws on purpose keeps its message`() = runTest {
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { throw ToolException("echo", "text must not be empty") }
        }
        val registered = server.tools.getValue("echo")
        val result = registered.handler(
            connection(),
            CallToolRequest(CallToolRequestParams("echo", buildJsonObject { put("text", "") })),
        )
        assertEquals(true, result.isError)
        assertEquals("KAIT-E104: text must not be empty", (result.content.single() as TextContent).text)
    }

    @Test
    fun `an exported tool that fails with another Kait exception answers its code without its message`() = runTest {
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { throw ProviderException(500, "upstream llm-7.internal said no") }
        }
        val result = server.tools.getValue("echo").handler(connection(), CallToolRequest(CallToolRequestParams("echo", null)))
        assertEquals(true, result.isError)
        assertEquals("Tool 'echo' failed (KAIT-E301).", (result.content.single() as TextContent).text)
    }

    @Test
    fun `an exported write that ended without a result says that it may have taken effect`() = runTest {
        val server = server()
        val failures = mapOf(
            "lost" to IllegalStateException("backend down at db-7.internal:5432"),
            "unknown" to UnknownToolOutcomeException("unknown", "refund-1"),
            "refused" to ToolException("refused", "no such order"),
        )
        server.kaitTools(Unit) {
            for ((name, failure) in failures) {
                writeTool<EchoInput>(name, "Refund", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> throw failure }
            }
            writeTool<EchoInput>("denied", "Refund", allow = { _, _ -> ToolDecision.Deny("not yours") }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "" }
        }
        suspend fun answer(name: String): String {
            val request = CallToolRequest(CallToolRequestParams(name, buildJsonObject { put("text", "x") }))
            val result = server.tools.getValue(name).handler(connection(), request)
            assertEquals(true, result.isError)
            return (result.content.single() as TextContent).text
        }

        assertEquals("No result was recorded for this tool call. Tool 'lost' may have taken effect.", answer("lost"))
        assertEquals("No result was recorded for this tool call. Tool 'unknown' may have taken effect (KAIT-E123).", answer("unknown"))
        assertEquals("KAIT-E104: no such order", answer("refused"))
        assertTrue("not yours" in answer("denied"))
    }

    @Test
    fun `an exported tool refuses arguments nested deeper than 64 levels`() = runTest {
        var runs = 0
        val server = server()
        server.kaitTools(Unit) {
            readTool<EchoInput>("echo", "Echo") { runs++; "echo" }
        }
        var deep: JsonElement = JsonPrimitive(1)
        repeat(10_000) { deep = JsonObject(mapOf("text" to deep)) }
        val result = server.tools.getValue("echo")
            .handler(connection(), CallToolRequest(CallToolRequestParams("echo", deep as JsonObject)))
        assertEquals(true, result.isError)
        assertTrue("KAIT-E142" in (result.content.single() as TextContent).text)
        assertEquals(0, runs)
    }
}
