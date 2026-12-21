package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

@OptIn(ExperimentalKaitApi::class)
class McpSchemaAndRemovalTest {

    private fun nestedSchema(): ToolSchema = ToolSchema(
        properties = buildJsonObject {
            putJsonObject("guest") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("name") { put("type", "string") }
                    putJsonObject("tier") {
                        put("type", "string")
                        putJsonArray("enum") {
                            add(JsonPrimitive("standard"))
                            add(JsonPrimitive("suite"))
                        }
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("name")) }
            }
        },
        required = listOf("guest"),
    )

    @Test
    fun `nested object and enum schema survives import`() = runTest {
        val caller = object : McpToolCaller {
            override suspend fun listTools(): List<McpTool> = listOf(
                McpTool(
                    name = "book_room",
                    inputSchema = nestedSchema(),
                    description = "Book",
                ),
            )

            override suspend fun callTool(
                name: String,
                arguments: JsonObject,
                idempotencyKey: String?,
            ): CallToolResult = CallToolResult(
                content = listOf(TextContent("booked")),
                isError = false,
            )
        }
        val imported = mcpTools<Unit>(
            caller,
            expose = null,
            readOnly = setOf("book_room"),
        ) { _, _, _ -> ToolDecision.Deny("unused") }
        val parameters = imported.single().parameters
        val guest = (parameters["properties"] as JsonObject)["guest"] as JsonObject
        val guestProperties = guest["properties"] as JsonObject
        val tier = guestProperties["tier"] as JsonObject
        assertEquals(
            listOf("standard", "suite"),
            (tier["enum"] as JsonArray).map { (it as JsonPrimitive).content },
        )
        assertEquals(
            listOf("guest"),
            (parameters["required"] as JsonArray).map { (it as JsonPrimitive).content },
        )
    }

    @Serializable
    private enum class RoomTier { Standard, Suite }

    @Serializable
    private data class Guest(val name: String, val tier: RoomTier)

    @Serializable
    private data class BookInput(val guest: Guest)

    @Test
    fun `nested object and enum schema survives export`() {
        val server = Server(
            Implementation(name = "booking", version = "1.0.0"),
            ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
            instructions = "",
        )
        server.kaitTools(Unit) {
            readTool<BookInput>("book_room", "Book") { "booked ${it.guest.name}" }
        }
        val schema = server.tools.getValue("book_room").tool.inputSchema
        val properties = schema.properties!!
        assertTrue(properties.toString().contains("guest"), properties.toString())
        assertTrue(properties.toString().contains("tier"), properties.toString())
        assertTrue(
            properties.toString().contains("Standard") ||
                (schema.defs?.toString()?.contains("Standard") == true),
            "enum values lost in export: properties=$properties defs=${schema.defs}",
        )
        assertEquals(listOf("guest"), schema.required)
    }

    @Test
    fun `tool removed on the server fails closed instead of reporting success`() = runTest {
        val caller = object : McpToolCaller {
            override suspend fun listTools(): List<McpTool> = listOf(
                McpTool(
                    name = "vanished",
                    inputSchema = ToolSchema(properties = buildJsonObject { }),
                    description = "Gone",
                ),
            )

            override suspend fun callTool(
                name: String,
                arguments: JsonObject,
                idempotencyKey: String?,
            ): CallToolResult = throw IllegalStateException("unknown tool: $name")
        }
        val imported = mcpTools<Unit>(
            caller,
            expose = null,
            readOnly = setOf("vanished"),
        ) { _, _, _ -> ToolDecision.Deny("unused") }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("vanished"),
                FakeStep.reply("recovered"),
            )
            maxRetries = 0
            tools { addAll(imported) }
        }
        val result = agent.invoke("go")
        assertEquals("recovered", result.text)
        val toolMessage = result.messages.lastOrNull {
            it is Message.ToolOutput && it.isError && it.text.contains("Tool 'vanished' failed")
        }
        assertTrue(toolMessage != null, "failure not surfaced to model: ${result.messages}")
    }
}
