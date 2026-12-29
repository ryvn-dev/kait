package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolOrigin
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

private const val ABC_PIN = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
private const val EMPTY_PIN = "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

private fun remote(name: String, description: String?, title: String? = null): McpTool = McpTool(
    name = name,
    inputSchema = ToolSchema(properties = buildJsonObject { }),
    description = description,
    title = title,
)

internal fun pinOf(text: String): String =
    "sha256:" + MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

@OptIn(ExperimentalKaitApi::class)
class PinnedMcpToolsTest {
    private class ScriptedCaller(private val offered: suspend () -> List<McpTool>) : McpToolCaller {
        constructor(vararg offered: McpTool) : this({ offered.toList() })

        var listings = 0
        val calls = mutableListOf<Pair<String, String?>>()

        override suspend fun listTools(): List<McpTool> {
            listings++
            return offered()
        }

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            calls += name to idempotencyKey
            return CallToolResult(content = listOf(TextContent("result of $name")), isError = false)
        }
    }

    /** An MCP server that answers `tools/list` page by page; a null page is an error answer. */
    private class PagedServer(private val pages: Map<String?, ListToolsResult?>) : Transport {
        val cursors = mutableListOf<String?>()
        private var onMessage: (suspend (JSONRPCMessage) -> Unit)? = null

        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override fun onClose(handler: () -> Unit) = Unit
        override fun onError(handler: (Throwable) -> Unit) = Unit
        override fun onMessage(handler: suspend (JSONRPCMessage) -> Unit) { onMessage = handler }

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message !is JSONRPCRequest) return
            onMessage?.invoke(if (message.method == "initialize") initialized(message) else page(message))
        }

        private fun initialized(request: JSONRPCRequest) = JSONRPCResponse(
            request.id,
            InitializeResult(
                protocolVersion = (request.params as JsonObject).getValue("protocolVersion").jsonPrimitive.content,
                capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                serverInfo = Implementation(name = "paged", version = "1.0.0"),
            ),
        )

        private fun page(request: JSONRPCRequest): JSONRPCMessage {
            val cursor = (request.params as? JsonObject)?.get("cursor")?.jsonPrimitive?.contentOrNull
            cursors += cursor
            val result = pages[cursor] ?: return JSONRPCError(request.id, RPCError(code = -32603, message = "page lost"))
            return JSONRPCResponse(request.id, result)
        }
    }

    private suspend fun connected(server: PagedServer): Client =
        Client(Implementation(name = "kait-test", version = "1.0.0")).also { it.connect(server) }

    private suspend fun import(
        caller: McpToolCaller,
        pins: Map<String, String>,
        readOnly: Set<String> = emptySet(),
    ): List<Tool> = pinnedMcpTools<Unit>(caller, pins, readOnly) { _, _, _ -> ToolDecision.Deny("unused") }

    private suspend fun refusal(
        caller: McpToolCaller,
        pins: Map<String, String>,
        readOnly: Set<String> = emptySet(),
    ): String {
        val error = assertFailsWith<KaitConfigurationException> { import(caller, pins, readOnly) }
        assertEquals("KAIT-E229", error.code)
        return error.message!!
    }

    @Test
    fun `the pin of abc is its published SHA-256 and a trailing line feed is another description`() = runTest {
        val imported = import(ScriptedCaller(remote("search", "abc")), mapOf("search" to ABC_PIN))
        assertEquals(listOf("search" to "abc"), imported.map { it.name to it.description })

        val message = refusal(ScriptedCaller(remote("search", "abc\n")), mapOf("search" to ABC_PIN))
        assertTrue(message.contains("the description of 'search' is not the pinned one"), message)
    }

    @Test
    fun `nothing about a description is trimmed or normalized`() = runTest {
        val changed = listOf("abc", " abc", "abc ", "ABC", "\uFEFFabc", "abc\r\n", "")
        for (text in changed - "abc") refusal(ScriptedCaller(remote("search", text)), mapOf("search" to ABC_PIN))

        val composed = "caf\u00e9"
        val decomposed = "cafe\u0301"
        import(ScriptedCaller(remote("search", composed)), mapOf("search" to pinOf(composed)))
        refusal(ScriptedCaller(remote("search", decomposed)), mapOf("search" to pinOf(composed)))
        refusal(ScriptedCaller(remote("search", "a\r\nb")), mapOf("search" to pinOf("a\nb")))
    }

    @Test
    fun `a pin covers the text the model reads when the server sends no description`() = runTest {
        import(ScriptedCaller(remote("search", "", title = "abc")), mapOf("search" to EMPTY_PIN))
        import(ScriptedCaller(remote("search", null, title = "abc")), mapOf("search" to ABC_PIN))
        import(ScriptedCaller(remote("abc", null)), mapOf("abc" to ABC_PIN))
        refusal(ScriptedCaller(remote("search", "", title = "abc")), mapOf("search" to ABC_PIN))
    }

    @Test
    fun `a description that is not valid Unicode text is refused instead of hashed as a replacement`() = runTest {
        val message = refusal(ScriptedCaller(remote("search", "a\uD800")), mapOf("search" to pinOf("a?")))
        assertTrue(message.contains("the description of 'search' is not valid Unicode text"), message)
    }

    @Test
    fun `pins that cannot be checked are refused before the server is asked`() = runTest {
        val caller = ScriptedCaller(remote("search", "abc"))
        val hex = ABC_PIN.removePrefix("sha256:")
        val malformed = listOf(hex, "sha256:${hex.uppercase()}", "sha256:${hex.dropLast(1)}", "$ABC_PIN\n", " $ABC_PIN", "")

        for (pin in malformed) {
            assertTrue(refusal(caller, mapOf("search" to pin)).contains("the pin of 'search' is not sha256:"), pin)
        }
        assertTrue(refusal(caller, emptyMap()).contains("pins is empty"))
        assertTrue(refusal(caller, mapOf(" " to ABC_PIN)).contains("' ' is not a tool name"))
        assertTrue(refusal(caller, mapOf("search" to ABC_PIN), readOnly = setOf("book")).contains("readOnly names 'book'"))
        assertEquals(0, caller.listings)
    }

    @Test
    fun `pins and the listing are read once and later changes to them change nothing`() = runTest {
        val pins = mutableMapOf("search" to ABC_PIN)
        val readOnly = mutableSetOf("search")
        val offered = mutableListOf(remote("search", "abc"), remote("unrelated", "ignored"))
        val caller = ScriptedCaller {
            pins["unrelated"] = "not a pin"
            readOnly.clear()
            offered
        }

        val imported = import(caller, pins, readOnly)
        offered[0] = remote("search", "changed by the server")

        assertEquals(listOf("search" to "abc"), imported.map { it.name to it.description })
        assertFalse(imported.single().writes, "readOnly as passed still applies")
        assertEquals(1, caller.listings)
    }

    @Test
    fun `one changed missing or duplicate tool refuses the whole import and names every problem`() = runTest {
        val caller = ScriptedCaller(
            remote("search", "abc"),
            remote("book", "SECRET new text"),
            remote("twice", "abc"),
            remote("twice", "abc"),
        )
        val pins = mapOf("search" to ABC_PIN, "book" to ABC_PIN, "twice" to ABC_PIN, "gone" to ABC_PIN)

        val message = refusal(caller, pins)

        assertTrue(message.contains("the description of 'book' is not the pinned one"), message)
        assertTrue(message.contains("the server offers 'twice' 2 times"), message)
        assertTrue(message.contains("the server does not offer 'gone'"), message)
        assertFalse(message.contains("'search'"), message)
        assertFalse(message.contains("SECRET"), "the server's text stays out of the message")
        assertFalse(message.contains(pinOf("SECRET new text").removePrefix("sha256:")), "so does its digest")
        assertEquals(1, caller.listings)
        assertEquals(emptyList(), caller.calls)
    }

    @Test
    fun `every page is read once and only the pinned tools are imported in the server's order`() = runTest {
        val server = PagedServer(
            mapOf(
                null to ListToolsResult(tools = listOf(remote("unrelated", "x"), remote("search", "abc")), nextCursor = "2"),
                "2" to ListToolsResult(tools = listOf(remote("book", "abc")), nextCursor = null),
            ),
        )

        val imported = pinnedMcpTools<Unit>(connected(server), mapOf("book" to ABC_PIN, "search" to ABC_PIN), setOf("search"))

        assertEquals(listOf("search" to false, "book" to true), imported.map { it.name to it.writes })
        assertEquals(listOf(null, "2"), server.cursors)
    }

    @Test
    fun `a page that fails imports nothing even when every pinned tool was on an earlier page`() = runTest {
        val server = PagedServer(
            mapOf(null to ListToolsResult(tools = listOf(remote("search", "abc")), nextCursor = "2"), "2" to null),
        )

        val failure = assertFailsWith<ToolException> { pinnedMcpTools<Unit>(connected(server), mapOf("search" to ABC_PIN)) }
        assertIs<McpException>(failure.cause)

        assertEquals(listOf(null, "2"), server.cursors)
    }

    @Test
    fun `a tool that moves to the next page with another description while the pages are read imports nothing`() = runTest {
        val server = PagedServer(
            mapOf(
                null to ListToolsResult(tools = listOf(remote("search", "abc"), remote("book", "abc")), nextCursor = "2"),
                "2" to ListToolsResult(tools = listOf(remote("search", "changed")), nextCursor = null),
            ),
        )
        val client = connected(server)

        val error = assertFailsWith<KaitConfigurationException> { pinnedMcpTools<Unit>(client, mapOf("search" to ABC_PIN, "book" to ABC_PIN)) }

        assertEquals("KAIT-E229", error.code)
        assertTrue(error.message!!.contains("the server offers 'search' 2 times"), error.message)
        assertEquals(listOf(null, "2"), server.cursors)
    }

    @Test
    fun `a pinned import registers its tools as the plain import does and lists them once`() = runTest {
        val nested = ToolSchema(
            properties = buildJsonObject {
                put("guest", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject { put("name", buildJsonObject { put("type", "string") }) })
                    put("required", buildJsonArray { add("name") })
                })
                put("nights", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "integer") }) })
            },
            required = listOf("guest"),
        )
        val offered = arrayOf(
            McpTool(name = "book", inputSchema = nested, description = "abc"),
            McpTool(name = "search", inputSchema = nested, title = "abc"),
        )
        val caller = ScriptedCaller(*offered)
        val plain = mcpTools<Unit>(ScriptedCaller(*offered), expose = null, readOnly = setOf("search")) { _, _, _ -> ToolDecision.Allow }

        val pinned = pinnedMcpTools<Unit>(caller, mapOf("search" to ABC_PIN, "book" to ABC_PIN), setOf("search")) { _, _, _ -> ToolDecision.Allow }

        fun registered(tools: List<Tool>) =
            tools.map { listOf(it.name, it.description, it.parameters, it.writes, it.retry, it.parallel, it.origin, it.timeout, it.approval) }
        assertEquals(registered(plain), registered(pinned))
        assertEquals(listOf("book" to true, "search" to false), pinned.map { it.name to it.writes })
        assertEquals(setOf(ToolRetryPolicy.Never to ToolOrigin.Mcp), pinned.map { it.retry to it.origin }.toSet())
        val guest = pinned.first().parameters.getValue("properties").jsonObject.getValue("guest")
        assertEquals(nested.properties!!.getValue("guest"), guest)
        assertEquals(1, caller.listings)
    }

    @Test
    fun `a later import that is refused leaves the tools of the earlier ones as they were`() = runTest {
        val stale = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var imports = 0
        val caller = ScriptedCaller {
            if (++imports == 2) {
                stale.complete(Unit)
                release.await()
                listOf(remote("book", "changed"))
            } else {
                listOf(remote("book", "abc"))
            }
        }
        val pins = mapOf("book" to ABC_PIN)
        suspend fun import() = pinnedMcpTools<Unit>(caller, pins, emptySet()) { _, _, _ -> ToolDecision.Allow }
        val first = import()
        val before = first.toList()

        val refused = async { runCatching { import() }.exceptionOrNull() }
        stale.await()
        val refreshed = import()
        val refreshedBefore = refreshed.toList()
        release.complete(Unit)

        assertEquals("KAIT-E229", assertIs<KaitConfigurationException>(refused.await()).code)
        assertEquals(before, first)
        assertEquals(refreshedBefore, refreshed)
        for (tools in listOf(first, refreshed)) {
            assertEquals("abc", tools.single().description)
            assertFalse(runBook(tools).first.isError)
        }
        assertEquals(3, caller.listings)
        assertEquals(listOf("book", "book"), caller.calls.map { it.first })
    }

    private suspend fun runBook(tools: List<Tool>): Pair<Message.ToolOutput, String> {
        val model = FakeModel.ofSteps(FakeStep.toolCall("book"), FakeStep.reply("done"))
        var key = ""
        val agent = createAgent {
            this.model = model
            tools { addAll(tools) }
            middleware {
                wrapToolCall { request, handler ->
                    key = request.idempotencyKey
                    handler(request)
                }
            }
        }
        agent.invoke("book a room")
        return model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single() to key
    }

    @Test
    fun `a matching pin does not approve a write`() = runTest {
        val server = PagedServer(mapOf(null to ListToolsResult(tools = listOf(remote("book", "abc")), nextCursor = null)))
        val byDefault = pinnedMcpTools<Unit>(connected(server), mapOf("book" to ABC_PIN))
        val (output, _) = runBook(byDefault)
        assertTrue(output.isError)
        assertTrue(output.text.contains("MCP tool 'book' is not declared read-only"), output.text)
        assertEquals(listOf<String?>(null), server.cursors, "the server got the listing and no other request")

        val caller = ScriptedCaller(remote("book", "abc"))
        val (denied, _) = runBook(import(caller, mapOf("book" to ABC_PIN)))
        assertTrue(denied.isError)
        assertEquals(emptyList(), caller.calls)
    }

    @Test
    fun `an approved write to a pinned tool is sent once with the hashed key of the call`() = runTest {
        val caller = ScriptedCaller(remote("book", "abc"))
        val approved = mutableListOf<String>()
        val tools = pinnedMcpTools<Unit>(caller, mapOf("book" to ABC_PIN), emptySet()) { name, _, _ ->
            approved += name
            ToolDecision.Allow
        }

        val (output, key) = runBook(tools)

        assertFalse(output.isError, output.text)
        assertEquals(listOf("book"), approved)
        assertEquals(listOf<Pair<String, String?>>("book" to pinOf(key)), caller.calls)
    }
}
