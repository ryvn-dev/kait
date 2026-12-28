@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

@OptIn(ExperimentalKaitApi::class)
class ToldSentencesPinTest {
    @Serializable
    private data class Page(val offset: Int = 0)

    private class ListingServer(private val tools: List<McpTool>) : Transport {
        private var onMessage: (suspend (JSONRPCMessage) -> Unit)? = null

        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override fun onClose(handler: () -> Unit) = Unit
        override fun onError(handler: (Throwable) -> Unit) = Unit
        override fun onMessage(handler: suspend (JSONRPCMessage) -> Unit) { onMessage = handler }

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message !is JSONRPCRequest) return
            if (message.method == "initialize") {
                onMessage?.invoke(
                    JSONRPCResponse(
                        message.id,
                        InitializeResult(
                            protocolVersion = (message.params as JsonObject)
                                .getValue("protocolVersion").jsonPrimitive.content,
                            capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                            serverInfo = Implementation(name = "listing", version = "1.0.0"),
                        ),
                    ),
                )
            } else {
                onMessage?.invoke(JSONRPCResponse(message.id, ListToolsResult(tools = tools, nextCursor = null)))
            }
        }
    }

    private fun server(): Server = Server(
        Implementation(name = "notes", version = "1.0.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
        instructions = "",
    )

    private suspend fun Server.answer(tool: String): CallToolResult {
        val connection = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(ClientConnection::class.java),
        ) { _, method, _ -> if (method.name == "getSessionId") "test-session" else null } as ClientConnection
        return tools.getValue(tool).handler(connection, CallToolRequest(CallToolRequestParams(tool, null)))
    }

    private fun CallToolResult.texts(): List<String> = content.map { (it as TextContent).text }

    @Test
    fun `an imported write with no allow check is denied with the fix`() = runTest {
        val remote = McpTool(
            name = "create_booking",
            inputSchema = ToolSchema(properties = buildJsonObject { }),
            description = "Create a booking",
        )
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"))
        client.connect(ListingServer(listOf(remote)))
        val imported = mcpTools<Unit>(client)
        val model = FakeModel.ofSteps(FakeStep.toolCall("create_booking"), FakeStep.reply("done"))

        createAgent {
            this.model = model
            tools { addAll(imported) }
        }.invoke("book")

        val output = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertEquals(
            "Error: tool call denied: MCP tool 'create_booking' is not declared read-only and no allow check " +
                "approved it; pass readOnly = setOf(\"create_booking\") if it has no side effects, or an allow " +
                "check that approves the call.",
            output.text,
        )
    }

    @Test
    fun `exported parts that are not sent are named by kind`() = runTest {
        val server = server().apply {
            kaitTools(Unit) {
                readTool<Page, ToolContent>("report", "Writes the report.") { _ ->
                    ToolContent("the report").withParts(
                        listOf(
                            FileContentPart("a".repeat(64), 3008, "image/png", "chart.png"),
                            FileContentPart("b".repeat(64), 12, "application/pdf"),
                            UnknownContentPart("acme.chart", JsonObject(emptyMap())),
                        ),
                    )
                }
            }
        }

        assertEquals(
            listOf(
                "the report\n\n[Not sent over MCP: file chart.png, image/png, 3008 bytes; " +
                    "file, application/pdf, 12 bytes; a part of type 'acme.chart']",
            ),
            server.answer("report").texts(),
        )
    }

    @Test
    fun `an exported tool failure without an explained message is fixed text`() = runTest {
        val server = server().apply {
            kaitTools(Unit) {
                readTool<Page>("broken", "Breaks.") { _ -> error("secret host") }
                readTool<Page>("misconfigured", "Is misconfigured.") { _ ->
                    throw KaitConfigurationException("KAIT-E216", "secret setting")
                }
            }
        }

        val broken = server.answer("broken")
        assertEquals(true, broken.isError)
        assertEquals(listOf("Tool 'broken' failed."), broken.texts())
        val misconfigured = server.answer("misconfigured")
        assertEquals(true, misconfigured.isError)
        assertEquals(listOf("Tool 'misconfigured' failed (KAIT-E216)."), misconfigured.texts())
    }
}
