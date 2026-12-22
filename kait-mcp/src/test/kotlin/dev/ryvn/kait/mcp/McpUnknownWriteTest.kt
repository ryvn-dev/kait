package dev.ryvn.kait.mcp

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

private const val OUTCOME = "dev.ryvn.kait/outcome"
private const val KEY = "dev.ryvn.kait/idempotencyKey"

/** One end of an in-process connection: what it sends reaches [peer] as the JSON text a real connection carries. */
private class Wire : Transport {
    lateinit var peer: Wire
    private var receive: suspend (JSONRPCMessage) -> Unit = {}
    private var closed: () -> Unit = {}

    override suspend fun start() = Unit
    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val text = McpJson.encodeToString(JSONRPCMessage.serializer(), message)
        peer.receive(McpJson.decodeFromString(JSONRPCMessage.serializer(), text))
    }
    override suspend fun close() = closed()
    override fun onClose(block: () -> Unit) { closed = block }
    override fun onError(block: (Throwable) -> Unit) = Unit
    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) { receive = block }
}

@Serializable
private data class Booking(val hotelId: String = "h1")

/** A write that may have taken effect stays unknown, under one key, when the tool sits behind an MCP server of Kait's. */
@OptIn(ExperimentalKaitApi::class)
class McpUnknownWriteTest {
    private val keys = CopyOnWriteArrayList<String>()

    private fun server(tools: ToolsBuilder<Unit>.() -> Unit): Server = Server(
        Implementation(name = "booking", version = "1.0.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools())),
        instructions = "",
    ).apply { kaitTools(Unit, tools) }

    private suspend fun imported(server: Server, readOnly: Set<String> = emptySet()): List<Tool> {
        val (near, far) = Wire() to Wire()
        near.peer = far
        far.peer = near
        server.createSession(far)
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"))
        client.connect(near)
        return mcpTools<Unit>(client, readOnly = readOnly) { _, _, _ -> ToolDecision.Allow }
    }

    private suspend fun Tool.run(key: String): String =
        (admit(buildJsonObject { put("hotelId", "h1") }, Unit) as ToolAdmission.Admitted).execute(key)

    private fun ToolsBuilder<Unit>.book(name: String = "book", outcome: () -> String) {
        writeTool<Booking>(name, "Book a room", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, key ->
            keys += key
            outcome()
        }
    }

    private suspend fun Server.answer(tool: String, meta: JsonObject? = null): JsonObject {
        val connection = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(io.modelcontextprotocol.kotlin.sdk.server.ClientConnection::class.java),
        ) { _, _, _ -> null } as io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
        val request = CallToolRequest(CallToolRequestParams(tool, buildJsonObject { put("hotelId", "h1") }, meta = meta?.let(::RequestMeta)))
        return McpJson.encodeToJsonElement(CallToolResult.serializer(), tools.getValue(tool).handler(connection, request)).jsonObject
    }

    @Test
    fun `a write another Kait server lost is unknown here too, under the key this side sent`() = runBlocking<Unit> {
        val server = server { book { throw java.io.IOException("connection reset after the request was sent") } }
        val book = imported(server).single()

        val thrown = assertFailsWith<UnknownToolOutcomeException> { book.run("trip-1:0:0") }
        assertEquals(sentKey("trip-1:0:0"), thrown.intentId)
        assertEquals("book", thrown.toolName)

        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("book"), FakeStep.reply("done"))
            tools { add(book) }
        }
        val finished = agent.stream("book").toList().filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
    }

    @Test
    fun `the key an importer sends reaches the exported write behind the tool's name, the same on a replay`() = runBlocking<Unit> {
        val tools = imported(server { book { "booked" }; book("refund") { "refunded" } }).associateBy { it.name }

        repeat(2) { assertEquals("booked", tools.getValue("book").run("trip-1:0:0")) }
        tools.getValue("refund").run("trip-1:0:0")
        tools.getValue("book").run("trip-1:0:1")

        val sent = sentKey("trip-1:0:0")
        assertEquals(listOf("book:$sent", "book:$sent", "refund:$sent", "book:${sentKey("trip-1:0:1")}"), keys)
    }

    @Test
    fun `a received key in any other form is ignored`() = runTest {
        val server = server { book { "booked" } }
        val hex = "0123456789abcdef".repeat(4)
        val malformed = listOf<JsonElement>(
            JsonPrimitive(hex), JsonPrimitive("sha256:"), JsonPrimitive("sha256:${hex.dropLast(1)}"), JsonPrimitive("sha256:${hex}0"),
            JsonPrimitive("sha256:${hex.uppercase()}"), JsonPrimitive("sha256:$hex\n"), JsonPrimitive(" sha256:$hex"),
            JsonPrimitive("trip-1:0:0"), JsonPrimitive(""), JsonPrimitive(7), JsonObject(mapOf("key" to JsonPrimitive("sha256:$hex"))),
        )

        for (key in malformed) repeat(2) { server.answer("book", JsonObject(mapOf(KEY to key))) }
        repeat(2) { server.answer("book") }

        assertTrue(keys.all { it.startsWith("external:book:") && hex !in it.lowercase() }, keys.toString())
        assertEquals(keys.size, keys.toSet().size, keys.toString())
        assertEquals(2 * malformed.size + 2, keys.size)
    }

    @Test
    fun `a write's own key wins over a received one`() = runBlocking<Unit> {
        val server = server {
            writeTool<Booking>("book", "Book a room", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "order:${input.hotelId}" }) { _, _, key ->
                keys += key
                "booked"
            }
        }
        imported(server).single().run("trip-1:0:0")
        assertEquals(listOf("order:h1"), keys)
    }

    @Test
    fun `only a write that may have taken effect is marked`() = runTest {
        val server = server {
            book("lost") { throw IllegalStateException("backend down") }
            book("unknown") { throw UnknownToolOutcomeException("unknown", "refund-1") }
            book("refused") { throw ToolException("refused", "no rooms") }
            book("done") { "booked" }
            writeTool<Booking>("denied", "Book a room", allow = { _, _ -> ToolDecision.Deny("not yours") }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "" }
            readTool<Booking>("search", "Search rooms") { _ -> throw IllegalStateException("backend down") }
        }

        for (tool in listOf("lost", "unknown")) {
            val answer = server.answer(tool)
            assertEquals("true", answer.getValue("isError").jsonPrimitive.content)
            assertEquals("unknown", answer["_meta"]?.jsonObject?.get(OUTCOME)?.jsonPrimitive?.content, answer.toString())
        }
        for (tool in listOf("refused", "done", "denied", "search")) assertNull(server.answer(tool)["_meta"], tool)
    }

    @Test
    fun `a read and an unmarked error stay failed`() = runBlocking<Unit> {
        fun caller(meta: String) = object : McpToolCaller {
            override suspend fun listTools(): List<McpTool> = listOf(McpTool(name = "book", inputSchema = ToolSchema(properties = buildJsonObject { })))
            override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult =
                McpJson.decodeFromString("""{"content":[{"type":"text","text":"no rooms"}],"isError":true,"_meta":$meta}""")
        }
        suspend fun failure(meta: String, readOnly: Set<String>): Exception = assertFailsWith<Exception> {
            mcpTools<Unit>(caller(meta), expose = null, readOnly = readOnly) { _, _, _ -> ToolDecision.Allow }.single().run("trip-1:0:0")
        }

        val marked = """{"$OUTCOME":"unknown"}"""
        assertTrue(failure(marked, readOnly = emptySet()) is UnknownToolOutcomeException)
        assertTrue(failure(marked, readOnly = setOf("book")) is ToolException)
        for (other in listOf("{}", """{"$OUTCOME":"failed"}""", """{"$OUTCOME":true}""", """{"$OUTCOME":{"unknown":true}}""")) {
            assertTrue(failure(other, readOnly = emptySet()) is ToolException, other)
        }

        val server = server { readTool<Booking>("search", "Search rooms") { _ -> throw IllegalStateException("backend down") } }
        assertFailsWith<ToolException> { imported(server, readOnly = setOf("search")).single().run("trip-1:0:0") }
    }
}
