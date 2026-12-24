package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolOrigin
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

@OptIn(ExperimentalKaitApi::class)
class McpToolsTest {

    private class FakeCaller : McpToolCaller {
        val calls = mutableListOf<String>()

        override suspend fun listTools(): List<McpTool> = listOf(
            McpTool(
                name = "search_hotels",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put("city", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("city"),
                ),
                description = "Search hotels",
            ),
            McpTool(
                name = "create_booking",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put("hotelId", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("hotelId"),
                ),
                description = "Create a booking",
            ),
        )

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += name
            return CallToolResult(
                content = listOf(TextContent("result of $name")),
                isError = false,
            )
        }
    }

    @Test
    fun `imported tools say that a server carries out their calls`() = runTest {
        val imported = mcpTools<Unit>(FakeCaller(), expose = null, readOnly = setOf("search_hotels")) { _, _, _ -> ToolDecision.Allow }
        assertEquals(
            mapOf("search_hotels" to ToolOrigin.Mcp, "create_booking" to ToolOrigin.Mcp),
            imported.associate { it.name to it.origin },
        )
        assertEquals(listOf(false, true), imported.map { it.writes })
    }

    @Test
    fun `declared read-only MCP tool runs and undeclared write is denied by default`() = runTest {
        val caller = FakeCaller()
        val imported = mcpTools<Unit>(
            caller,
            expose = null,
            readOnly = setOf("search_hotels"),
        ) { name, _, _ -> ToolDecision.Deny("not approved: $name") }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("search_hotels", buildJsonObject { put("city", "Taipei") }),
                FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "h1") }),
                FakeStep.reply("done"),
            )
            tools { addAll(imported) }
        }

        val result = agent.invoke("search then book")

        assertEquals("done", result.text)
        assertEquals(listOf("search_hotels"), caller.calls)
        val search = imported.first { it.name == "search_hotels" }
        assertEquals(false, search.writes)
        assertTrue(search.parameters.toString().contains("\"city\""))
        assertEquals(true, imported.first { it.name == "create_booking" }.writes)
    }

    @Test
    fun `approved MCP write tool runs through the allow check`() = runTest {
        val caller = FakeCaller()
        val imported = mcpTools<Unit>(
            caller,
            expose = setOf("create_booking"),
            readOnly = emptySet(),
        ) { _, _, _ -> ToolDecision.Allow }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "h1") }),
                FakeStep.reply("booked"),
            )
            tools { addAll(imported) }
        }

        assertEquals("booked", agent.invoke("book").text)
        assertEquals(listOf("create_booking"), caller.calls)
    }

    @Serializable
    private data class BookingInput(val hotelId: String)

    @Test
    fun `exported write tool keeps its allow check for MCP callers`() = runTest {
        var executed = 0
        val server = Server(
            Implementation(name = "booking", version = "1.0.0"),
            ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
            instructions = "",
        )
        server.kaitTools(Unit) {
            writeTool<BookingInput>(
                "create_booking",
                "Create a booking",
                allow = { _, _ -> ToolDecision.Deny("confirmation required") },
                repeat = WriteRepeat.NewWrite,
            ) { input, _, _ ->
                executed++
                "booked ${input.hotelId}"
            }
        }
        val registered = server.tools.getValue("create_booking")
        val connection = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(ClientConnection::class.java),
        ) { _, method, _ ->
            if (method.name == "getSessionId") "test-session" else null
        } as ClientConnection

        val result = registered.handler(
            connection,
            CallToolRequest(
                CallToolRequestParams(
                    "create_booking",
                    buildJsonObject { put("hotelId", "h1") },
                ),
            ),
        )

        assertEquals(true, result.isError)
        assertEquals(0, executed)
        assertTrue(
            (result.content.first() as TextContent).text.contains("confirmation required"),
        )
    }
}
