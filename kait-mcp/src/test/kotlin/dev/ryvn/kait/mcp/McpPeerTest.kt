package dev.ryvn.kait.mcp

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

internal class ScriptedPeer : Transport {
    var tools: List<McpTool> = listOf(tool("search"), tool("book"))
    var nextCursor: String? = null
    var page: (cursor: String) -> ListToolsResult = { ListToolsResult(tools = emptyList(), nextCursor = null) }
    var protocolVersion: String? = null
    var closeOnInitialize: Boolean = false
    var listsOnlyWithParams: Boolean = false
    var refusesConnection: Boolean = false
    var callHandler: suspend (name: String, arguments: JsonObject) -> CallToolResult =
        { name, _ -> CallToolResult(content = listOf(TextContent("result of $name")), isError = false) }
    val sent = mutableListOf<JSONRPCMessage>()
    val notifications = mutableListOf<String>()
    var closed = false
    private var messageHandler: (suspend (JSONRPCMessage) -> Unit)? = null
    private var closeHandler: (() -> Unit)? = null

    override suspend fun start() = Unit
    override fun onClose(handler: () -> Unit) { closeHandler = handler }
    override fun onError(handler: (Throwable) -> Unit) = Unit
    override fun onMessage(handler: suspend (JSONRPCMessage) -> Unit) { messageHandler = handler }
    override suspend fun close() {
        if (!closed) { closed = true; closeHandler?.invoke() }
    }

    suspend fun dropConnection() = close()

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        if (refusesConnection) throw McpException(-32603, "Error while sending message: Connection refused")
        sent += message
        when (message) {
            is JSONRPCNotification -> notifications += message.method
            is JSONRPCRequest -> respond(message)
            else -> Unit
        }
    }

    private suspend fun respond(request: JSONRPCRequest) {
        val handler = messageHandler ?: return
        when (request.method) {
            "initialize" -> {
                if (closeOnInitialize) { close(); return }
                val requested = (request.params as? JsonObject)
                    ?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
                handler(
                    JSONRPCResponse(
                        request.id,
                        InitializeResult(
                            protocolVersion = protocolVersion ?: requested ?: "2025-06-18",
                            capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                            serverInfo = Implementation(name = "peer", version = "1.0.0"),
                        ),
                    ),
                )
            }
            "tools/list" -> {
                if (listsOnlyWithParams && request.params == null) {
                    handler(JSONRPCResponse(request.id, EmptyResult()))
                    return
                }
                val cursor = (request.params as? JsonObject)?.get("cursor")?.jsonPrimitive?.contentOrNull
                val result = if (cursor == null) ListToolsResult(tools = tools, nextCursor = nextCursor) else page(cursor)
                handler(JSONRPCResponse(request.id, result))
            }
            "tools/call" -> {
                val params = (request.params as JsonObject)
                val name = params.getValue("name").jsonPrimitive.content
                val arguments = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
                if (name !in tools.map { it.name }) {
                    handler(JSONRPCError(request.id, RPCError(code = -32602, message = "unknown tool $name")))
                } else {
                    handler(JSONRPCResponse(request.id, callHandler(name, arguments)))
                }
            }
            else -> handler(
                JSONRPCError(request.id, RPCError(code = -32601, message = "method not found")),
            )
        }
    }

    companion object {
        fun tool(name: String): McpTool = McpTool(
            name = name,
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("city", buildJsonObject { put("type", "string") })
                },
                required = listOf("city"),
            ),
            description = "Tool $name",
        )
    }
}

@OptIn(ExperimentalKaitApi::class)
class McpPeerTest {

    private suspend fun connected(peer: ScriptedPeer): Client {
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"))
        client.connect(peer)
        return client
    }

    private suspend fun runImported(
        peer: ScriptedPeer,
        toolName: String,
        readOnly: Set<String> = setOf("search"),
        allow: suspend (String, JsonObject, Unit) -> ToolDecision =
            { _, _, _ -> ToolDecision.Allow },
    ): Pair<String, FakeModel> {
        val client = connected(peer)
        val imported = mcpTools<Unit>(client, readOnly = readOnly, allow = allow)
        val model = FakeModel.ofSteps(
            FakeStep.toolCall(toolName, buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }
        val result = agent.invoke("go")
        val toolText = model.requests.last().messages
            .filterIsInstance<Message.ToolOutput>().joinToString("\n") { it.text }
        return (result.text + "\n" + toolText) to model
    }

    @Test
    fun `handshake with a mismatched protocol version fails to connect`() = runTest {
        val peer = ScriptedPeer().apply { protocolVersion = "1999-01-01" }
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"))
        assertFailsWith<Exception> { client.connect(peer) }
    }

    @Test
    fun `peer closing during initialize fails the connect instead of hanging`() = runTest {
        val peer = ScriptedPeer().apply { closeOnInitialize = true }
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"))
        assertFailsWith<Exception> { client.connect(peer) }
    }

    @Test
    fun `an imported write sends the digits its arguments were written with`() = runTest {
        for (amount in listOf("100", "19.9", "19.90", "100.00", "1e2", "0.123456789012345678", "9007199254740993", "123456789012345678901234567890")) {
            val peer = ScriptedPeer()
            val arguments = Json.parseToJsonElement("""{"city":"Taipei","lines":[{"amount":$amount,"note":"19.90"}],"memo":null}""").jsonObject
            val model = FakeModel.ofSteps(FakeStep.toolCall("book", arguments), FakeStep.reply("done"))
            val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search"), allow = { _, _, _ -> ToolDecision.Allow })

            createAgent {
                this.model = model
                tools { addAll(imported) }
            }.invoke("go")

            val call = peer.sent.filterIsInstance<JSONRPCRequest>().single { it.method == "tools/call" }
            val wire = McpJson.encodeToString(JSONRPCMessage.serializer(), call)
            assertTrue("\"arguments\":$arguments" in wire, wire)
        }
    }

    @Test
    fun `empty tool list imports no tools`() = runTest {
        val peer = ScriptedPeer().apply { tools = emptyList() }
        val imported = mcpTools<Unit>(connected(peer))
        assertEquals(emptyList(), imported.map { it.name })
    }

    @Test
    fun `expose naming a missing tool fails naming what is available`() = runTest {
        val peer = ScriptedPeer()
        val error = assertFailsWith<IllegalArgumentException> {
            mcpTools<Unit>(connected(peer), expose = setOf("nope"))
        }
        assertTrue(error.message!!.contains("nope"))
        assertTrue(error.message!!.contains("search"))
    }

    @Test
    fun `duplicate remote tool names fail at import`() = runTest {
        val peer = ScriptedPeer().apply {
            tools = listOf(ScriptedPeer.tool("search"), ScriptedPeer.tool("search"))
        }
        assertFailsWith<Exception> { mcpTools<Unit>(connected(peer)) }
    }

    @Test
    fun `remote tool name Kait cannot register fails at import`() = runTest {
        val peer = ScriptedPeer().apply { tools = listOf(ScriptedPeer.tool("bad name!")) }
        val error = assertFailsWith<KaitConfigurationException> { mcpTools<Unit>(connected(peer)) }
        assertEquals("KAIT-E213", error.code)
        assertTrue(error.message!!.contains("'bad name!'"), error.message)
        assertTrue(error.message!!.contains("^[a-zA-Z0-9_-]{1,64}$"), error.message)
        assertTrue(error.message!!.contains("expose"), error.message)
        assertTrue(error.message!!.contains("rename it on the server"), error.message)
    }

    @Test
    fun `expose leaves out a remote tool whose name Kait cannot register`() = runTest {
        val peer = ScriptedPeer().apply { tools = listOf(ScriptedPeer.tool("search"), ScriptedPeer.tool("files.read")) }
        val imported = mcpTools<Unit>(connected(peer), expose = setOf("search"))
        assertEquals(listOf("search"), imported.map { it.name })
    }

    @Test
    fun `tool list pagination is followed to the end`() = runTest {
        val peer = ScriptedPeer().apply { nextCursor = "page-2" }
        val imported = mcpTools<Unit>(connected(peer))
        val listRequests = peer.sent.filterIsInstance<JSONRPCRequest>()
            .count { it.method == "tools/list" }
        assertEquals(2, listRequests)
        assertEquals(listOf("search", "book"), imported.map { it.name })
    }

    private fun ScriptedPeer.listCursors(): List<String?> =
        sent.filterIsInstance<JSONRPCRequest>().filter { it.method == "tools/list" }
            .map { (it.params as? JsonObject)?.get("cursor")?.jsonPrimitive?.contentOrNull }

    private fun ScriptedPeer.threePages() {
        nextCursor = "c2"
        page = { cursor ->
            when (cursor) {
                "c2" -> ListToolsResult(tools = listOf(ScriptedPeer.tool("refund")), nextCursor = "c3")
                "c3" -> ListToolsResult(tools = listOf(ScriptedPeer.tool("cancel")), nextCursor = null)
                else -> error("unexpected cursor $cursor")
            }
        }
    }

    @Test
    fun `every tool list page is imported in order with its cursor sent`() = runTest {
        val peer = ScriptedPeer().apply { threePages() }
        val imported = mcpTools<Unit>(connected(peer))
        assertEquals(listOf("search", "book", "refund", "cancel"), imported.map { it.name })
        assertEquals(listOf(null, "c2", "c3"), peer.listCursors())
    }

    @Test
    fun `expose can name a tool that is only on a later page`() = runTest {
        val peer = ScriptedPeer().apply { threePages() }
        val imported = mcpTools<Unit>(connected(peer), expose = setOf("refund"))
        assertEquals(listOf("refund"), imported.map { it.name })
    }

    @Test
    fun `a repeated tool list cursor fails naming the server behaviour`() = runTest {
        val peer = ScriptedPeer().apply {
            nextCursor = "loop"
            page = { ListToolsResult(tools = emptyList(), nextCursor = "loop") }
        }
        val error = assertFailsWith<ToolException> { mcpTools<Unit>(connected(peer)) }
        assertEquals("KAIT-E104", error.code)
        assertTrue(error.message!!.contains("cursor 'loop' twice"), error.message)
        assertEquals(listOf(null, "loop"), peer.listCursors())
    }

    @Test
    fun `a tool list that never ends stops at the page cap`() = runTest {
        val peer = ScriptedPeer().apply {
            nextCursor = "1"
            page = { cursor -> ListToolsResult(tools = emptyList(), nextCursor = "${cursor.toInt() + 1}") }
        }
        val error = assertFailsWith<ToolException> { mcpTools<Unit>(connected(peer)) }
        assertTrue(error.message!!.contains("after 100 tools/list pages"), error.message)
        assertEquals(100, peer.listCursors().size)
    }

    @Test
    fun `text result reaches the model as the tool result`() = runTest {
        val (text, _) = runImported(ScriptedPeer(), "search")
        assertTrue(text.contains("result of search"), text)
    }

    @Test
    fun `structured content reaches the model when there is no text`() = runTest {
        val peer = ScriptedPeer().apply {
            callHandler = { _, _ ->
                CallToolResult(
                    content = emptyList(),
                    isError = false,
                    structuredContent = buildJsonObject { put("price", JsonPrimitive(42)) },
                )
            }
        }
        val (text, _) = runImported(peer, "search")
        assertTrue(text.contains("42"), text)
    }

    @Test
    fun `isError result becomes tool error feedback not a run failure`() = runTest {
        val peer = ScriptedPeer().apply {
            callHandler = { _, _ ->
                CallToolResult(content = listOf(TextContent("no rooms")), isError = true)
            }
        }
        val (text, model) = runImported(peer, "search")
        assertTrue(text.contains("done"), text)
        assertTrue(text.contains("no rooms"), text)
        val toolMessage = model.requests.last().messages
            .filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolMessage.isError)
    }

    // A server on MCP Kotlin SDK 0.2.0 or 0.3.0 does this: it answers a tools/list without params with an empty result.
    @Test
    fun `tools are imported from a server that lists them only when the request has params`() = runTest {
        val peer = ScriptedPeer().apply { listsOnlyWithParams = true }

        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search"))

        assertEquals(listOf("search", "book"), imported.map { it.name })
        val listing = peer.sent.filterIsInstance<JSONRPCRequest>().single { it.method == "tools/list" }
        assertEquals(JsonObject(emptyMap()), listing.params)
    }

    @Test
    fun `unknown tool at call time becomes tool error feedback`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        val imported = mcpTools<Unit>(client, readOnly = setOf("search"))
        peer.tools = listOf(ScriptedPeer.tool("book"))
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }
        assertEquals("done", agent.invoke("go").text)
        val toolText = model.requests.last().messages
            .filterIsInstance<Message.ToolOutput>().joinToString("\n") { it.text }
        assertTrue("""KAIT-E104: MCP tool 'search' failed with MCP error -32602: "unknown tool search".""" in toolText, toolText)
    }

    @Test
    fun `write tool denied by allow never reaches the peer`() = runTest {
        var calls = 0
        val peer = ScriptedPeer().apply {
            callHandler = { name, _ ->
                calls++
                CallToolResult(content = listOf(TextContent("result of $name")), isError = false)
            }
        }
        val (text, _) = runImported(peer, "book") { _, _, _ ->
            ToolDecision.Deny("needs confirmation")
        }
        assertEquals(0, calls)
        assertTrue(text.contains("needs confirmation"), text)
    }

    private fun ScriptedPeer.sentCallMeta(): List<JsonObject?> =
        sent.filterIsInstance<JSONRPCRequest>().filter { it.method == "tools/call" }
            .map { (it.params as JsonObject)["_meta"] as? JsonObject }

    @Test
    fun `an approved write sends a SHA-256 of its idempotency key in the call metadata and a read sends none`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        val keys = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book", buildJsonObject { put("city", "Taipei") }),
                FakeStep.toolCall("search", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("done"),
            )
            tools { addAll(imported) }
            middleware {
                wrapToolCall { request, handler ->
                    keys += request.idempotencyKey
                    handler(request)
                }
            }
        }
        agent.invoke("go")
        val (write, read) = peer.sentCallMeta()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(keys.first().toByteArray(Charsets.UTF_8))
        val expected = "sha256:" + digest.joinToString("") { "%02x".format(it) }
        assertEquals(expected, write?.get("dev.ryvn.kait/idempotencyKey")?.jsonPrimitive?.content, write.toString())
        assertTrue(keys.first() !in peer.sent.toString(), "the operation id itself never reaches the server")
        assertEquals(null, read?.get("dev.ryvn.kait/idempotencyKey"), read.toString())
    }

    private val cityKey: Map<String, (JsonObject, Unit) -> String> =
        mapOf("book" to { arguments, _ -> "booking:${arguments.getValue("city").jsonPrimitive.content}" })

    /** The key the peer gets for one booking in Taipei by the imported tool. */
    private suspend fun ScriptedPeer.keyOfABooking(imported: List<Tool>): String? {
        createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("book", buildJsonObject { put("city", "Taipei") }), FakeStep.reply("done"))
            tools { addAll(imported) }
        }.invoke("go")
        return sentCallMeta().single()?.get("dev.ryvn.kait/idempotencyKey")?.jsonPrimitive?.content
    }

    @Test
    fun `a key function given to mcpTools makes the key that the server gets`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search"), idempotencyKeys = cityKey) { _, _, _ -> ToolDecision.Allow }

        assertEquals("sha256:aec166b084d0c0e4699c535ab30140bd7ff4114b172f3480080026d785696261", peer.keyOfABooking(imported))
    }

    @Test
    fun `a key function given to pinnedMcpTools makes the key that the server gets`() = runTest {
        val peer = ScriptedPeer()
        val imported = pinnedMcpTools<Unit>(connected(peer), mapOf("book" to pinOf("Tool book")), idempotencyKeys = cityKey) { _, _, _ -> ToolDecision.Allow }

        assertEquals("sha256:aec166b084d0c0e4699c535ab30140bd7ff4114b172f3480080026d785696261", peer.keyOfABooking(imported))
    }

    @Test
    fun `approved write tool reaches the peer exactly once`() = runTest {
        var calls = 0
        val peer = ScriptedPeer().apply {
            callHandler = { name, _ ->
                calls++
                CallToolResult(content = listOf(TextContent("result of $name")), isError = false)
            }
        }
        runImported(peer, "book")
        assertEquals(1, calls)
    }

    private suspend fun outcomeOf(imported: List<Tool>, toolName: String): ToolCallOutcome {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall(toolName), FakeStep.reply("done"))
            tools { addAll(imported) }
        }
        return agent.stream("go").toList().filterIsInstance<AgentEvent.ToolFinished>().single().outcome
    }

    @Test
    fun `a call the server does not answer ends at callTimeout and a write ends unknown`() = runTest {
        val peer = ScriptedPeer().apply { callHandler = { _, _ -> awaitCancellation() } }
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search"), callTimeout = 2.seconds) { _, _, _ ->
            ToolDecision.Allow
        }
        assertEquals(ToolCallOutcome.Unknown, outcomeOf(imported, "book"))
        assertEquals(2_000, testScheduler.currentTime)
        assertEquals(ToolCallOutcome.Failed, outcomeOf(imported, "search"))
        assertEquals(4_000, testScheduler.currentTime)
    }

    @Test
    fun `a call that ends at callTimeout tells the server that it was cancelled`() = runTest {
        val peer = ScriptedPeer().apply { callHandler = { _, _ -> awaitCancellation() } }
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search"), callTimeout = 2.seconds) { _, _, _ ->
            ToolDecision.Allow
        }
        assertEquals(ToolCallOutcome.Failed, outcomeOf(imported, "search"))
        delay(1.seconds)
        assertTrue("notifications/cancelled" in peer.notifications, "the server was sent ${peer.notifications}")
    }

    @Test
    fun `a call longer than the SDK's minute needs a longer callTimeout`() = runTest {
        val peer = ScriptedPeer().apply {
            callHandler = { name, _ ->
                delay(90.seconds)
                CallToolResult(content = listOf(TextContent("result of $name")), isError = false)
            }
        }
        val client = connected(peer)
        val readOnly = setOf("search")
        assertEquals(ToolCallOutcome.Failed, outcomeOf(mcpTools<Unit>(client, readOnly = readOnly), "search"))
        assertEquals(60_000, testScheduler.currentTime)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("Tool search".toByteArray())
        val pins = mapOf("search" to "sha256:" + digest.joinToString("") { "%02x".format(it) })
        val longer = listOf(
            mcpTools<Unit>(client, readOnly = readOnly, callTimeout = 100.seconds),
            mcpTools<Unit>(client, readOnly = readOnly, approval = null, callTimeout = 100.seconds),
            pinnedMcpTools<Unit>(client, pins, readOnly = readOnly, callTimeout = 100.seconds),
            pinnedMcpTools<Unit>(client, pins, readOnly = readOnly, approval = null, callTimeout = 100.seconds),
        )
        for (imported in longer) assertEquals(ToolCallOutcome.Completed, outcomeOf(imported, "search"))
    }

    @Test
    fun `a callTimeout out of range imports nothing and asks the server for nothing`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        val sent = peer.sent.size
        for (bad in listOf(0.seconds, (-1).seconds, 1.microseconds, 25.hours, Duration.INFINITE)) {
            val errors = listOf(
                assertFailsWith<KaitConfigurationException> { mcpTools<Unit>(client, callTimeout = bad) },
                assertFailsWith<KaitConfigurationException> { mcpTools<Unit>(client, approval = null, callTimeout = bad) },
                assertFailsWith<KaitConfigurationException> { pinnedMcpTools<Unit>(client, emptyMap(), callTimeout = bad) },
            )
            assertTrue(errors.all { it.code == "KAIT-E216" && "callTimeout" in it.message!! }, "$bad: ${errors.map { it.message }}")
        }
        assertEquals(sent, peer.sent.size)
    }

    @Test
    fun `peer closing mid-call surfaces as tool error feedback`() = runTest {
        lateinit var peer: ScriptedPeer
        peer = ScriptedPeer().apply {
            callHandler = { _, _ ->
                peer.dropConnection()
                CompletableDeferred<CallToolResult>().await()
            }
        }
        val (text, _) = runImported(peer, "search")
        assertTrue(text.contains("done"), text)
    }

    private fun ScriptedPeer.calls(): List<JSONRPCRequest> = sent.filterIsInstance<JSONRPCRequest>().filter { it.method == "tools/call" }

    /** One call of [toolName] through an agent: how it ended, what the model read of it and what the error hook was told. */
    private suspend fun finished(imported: List<Tool>, toolName: String): Triple<ToolCallOutcome, String, String?> {
        var reported: String? = null
        val model = FakeModel.ofSteps(
            FakeStep.toolCall(toolName, buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            onToolError = { _, error -> reported = error.message }
            tools { addAll(imported) }
        }
        val outcome = agent.stream("go").toList().filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        return Triple(outcome, model.requests.last().messages.filterIsInstance<Message.ToolOutput>().joinToString("\n") { it.text }, reported)
    }

    @Test
    fun `a write on a client without a transport is not sent and ends failed`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        peer.dropConnection()
        assertEquals(ToolCallOutcome.Failed, finished(imported, "book").first)
        assertEquals(0, peer.calls().size)
    }

    @Test
    fun `a write that was not sent tells the model that nothing reached the server`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        peer.dropConnection()
        val text = finished(imported, "book").second
        assertTrue(
            "KAIT-E104: MCP tool 'book' was not called: the MCP client is not connected, so nothing was sent to the server." in text,
            text,
        )
        assertFalse("KAIT-E123" in text, text)
    }

    @Test
    fun `a write that was not sent and is called again carries a new key and reaches the server once`() = runTest {
        val first = ScriptedPeer()
        val second = ScriptedPeer()
        val client = connected(first)
        var asked = 0
        val imported = mcpTools<Unit>(client, readOnly = setOf("search")) { _, _, _ ->
            asked++
            if (asked == 2) first.dropConnection()
            if (asked == 3) client.connect(second)
            ToolDecision.Allow
        }
        val book = FakeStep.toolCall("book", buildJsonObject { put("city", "Taipei") })
        val agent = createAgent {
            model = FakeModel.ofSteps(book, book, book, FakeStep.reply("done"))
            tools { addAll(imported) }
        }
        val outcomes = agent.stream("go").toList().filterIsInstance<AgentEvent.ToolFinished>().map { it.outcome }
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Failed, ToolCallOutcome.Completed), outcomes)
        val keys = (first.calls() + second.calls()).map { (it.params as JsonObject).getValue("_meta").jsonObject.getValue(IDEMPOTENCY_KEY_META) }
        assertEquals(1, first.calls().size)
        assertEquals(1, second.calls().size)
        assertEquals(2, keys.toSet().size, "$keys")
    }

    @Test
    fun `a write whose connection closes after the call was handed to the SDK stays unknown`() = runTest {
        lateinit var peer: ScriptedPeer
        peer = ScriptedPeer().apply {
            callHandler = { _, _ ->
                peer.dropConnection()
                CompletableDeferred<CallToolResult>().await()
            }
        }
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        val (outcome, told, reported) = finished(imported, "book")
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals(TOLD_UNKNOWN, told)
        assertTrue("KAIT-E123" in reported!! && "The request ended with MCP error" in reported, reported)
        assertEquals(1, peer.calls().size)
    }

    @Test
    fun `a write the SDK refuses after Kait's own check stays unknown`() = runTest {
        // What the SDK throws when the connection closes between Kait's look at the transport and its own.
        val caller = object : McpToolCaller {
            override suspend fun listTools(): List<McpTool> = listOf(ScriptedPeer.tool("book"))

            override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult =
                throw IllegalStateException("Not connected")
        }
        val imported = mcpTools<Unit>(caller, expose = null, readOnly = emptySet()) { _, _, _ -> ToolDecision.Allow }
        val (outcome, text) = finished(imported, "book")
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals(TOLD_UNKNOWN, text)
    }

    @Test
    fun `a write over HTTP whose server refuses the connection stays unknown`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        peer.refusesConnection = true
        val (outcome, told, reported) = finished(imported, "book")
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals(TOLD_UNKNOWN, told)
        assertTrue("""The request ended with MCP error -32603: "Error while sending message: Connection refused".""" in reported!!, reported)
    }

    @Test
    fun `a read on a client without a transport fails as before`() = runTest {
        val peer = ScriptedPeer()
        val imported = mcpTools<Unit>(connected(peer), readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }
        peer.dropConnection()
        val (outcome, text) = finished(imported, "search")
        assertEquals(ToolCallOutcome.Failed, outcome)
        assertTrue("""KAIT-E104: MCP tool 'search' failed with MCP error -32000: "Not connected".""" in text, text)
        assertEquals(0, peer.calls().size)
    }

    @Test
    fun `concurrent calls keep their own results`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val peer = ScriptedPeer().apply {
            tools = listOf(ScriptedPeer.tool("search"), ScriptedPeer.tool("lookup"))
            callHandler = { name, arguments ->
                if (name == "search") gate.await()
                CallToolResult(
                    content = listOf(TextContent("$name:${arguments["city"]}")),
                    isError = false,
                )
            }
        }
        val client = connected(peer)
        val imported = mcpTools<Unit>(client, readOnly = setOf("search", "lookup"))
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            tools { addAll(imported) }
        }
        val running = async { agent.invoke("go") }
        gate.complete(Unit)
        assertEquals("done", running.await().text)
    }

    @Test
    fun `closing the client twice does not throw`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        client.close()
        client.close()
        assertTrue(peer.closed)
    }

    @Test
    fun `importing after the client closed fails instead of returning tools`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        client.close()
        assertFailsWith<Exception> { mcpTools<Unit>(client) }
    }

    @Test
    fun `importing on a client without a transport says to connect it`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        client.close()
        val listed = peer.sent.size
        val words = "KAIT-E104: MCP server's tools could not be listed: the MCP client is not connected. Call " +
            "client.connect(transport) before mcpTools or pinnedMcpTools, and import again after a reconnect."
        assertEquals(words, assertFailsWith<ToolException> { mcpTools<Unit>(client) }.message)
        assertEquals(words, assertFailsWith<ToolException> { pinnedMcpTools<Unit>(client, pins = mapOf("search" to "sha256:" + "a".repeat(64))) }.message)
        assertEquals(listed, peer.sent.size)
    }

    @Test
    fun `importing from a server that refuses the connection quotes the MCP error and says what to check`() = runTest {
        val peer = ScriptedPeer()
        val client = connected(peer)
        peer.refusesConnection = true
        val words = "KAIT-E104: MCP server's tools could not be listed: MCP error -32603: " +
            "\"Error while sending message: Connection refused\". Check that the server is running and can be reached, " +
            "then import again."
        assertEquals(words, assertFailsWith<ToolException> { mcpTools<Unit>(client) }.message)
        assertEquals(words, assertFailsWith<ToolException> { pinnedMcpTools<Unit>(client, pins = mapOf("search" to "sha256:" + "a".repeat(64))) }.message)
    }
}
