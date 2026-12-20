package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

internal interface McpToolCaller {
    suspend fun listTools(): List<McpTool>
    suspend fun callTool(name: String, arguments: JsonObject): CallToolResult
}

private const val MAX_TOOL_LIST_PAGES = 100

private class ClientToolCaller(private val client: Client) : McpToolCaller {
    override suspend fun listTools(): List<McpTool> {
        val tools = mutableListOf<McpTool>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_TOOL_LIST_PAGES) {
            val request = if (cursor == null) {
                ListToolsRequest()
            } else {
                ListToolsRequest(PaginatedRequestParams(cursor = cursor))
            }
            val page = client.listTools(request)
            tools += page.tools
            val next = page.nextCursor ?: return tools
            if (!seenCursors.add(next)) {
                throw ToolException(
                    "tools/list",
                    "MCP server returned the tools/list cursor '$next' twice, so its pagination " +
                        "never ends. Fix the server's nextCursor, or connect to a server that " +
                        "pages its tool list correctly.",
                )
            }
            cursor = next
        }
        throw ToolException(
            "tools/list",
            "MCP server still returned a nextCursor after $MAX_TOOL_LIST_PAGES tools/list pages, " +
                "the most Kait reads. Fix the server's pagination so its last page has no " +
                "nextCursor, or serve the tool list in fewer, larger pages.",
        )
    }

    override suspend fun callTool(name: String, arguments: JsonObject): CallToolResult =
        client.callTool(CallToolRequest(CallToolRequestParams(name, arguments)))
}

/**
 * Imports tools from a connected MCP [client] as Kait tools, ready for
 * `tools { addAll(imported) }` inside `createAgent`.
 *
 * External metadata is not authorization: a tool is a read tool only when
 * its name is listed in [readOnly] by your code. Every other imported tool
 * is a write tool gated by [allow], which denies by default. [expose]
 * limits which server tools are imported at all. The `tools/list`
 * pagination is followed to the end, at most 100 pages; a repeated cursor
 * or a nextCursor on the 100th page throws [ToolException] (KAIT-E104). An
 * imported tool whose name does not match Kait's tool name rule
 * `^[a-zA-Z0-9_-]{1,64}$` throws [KaitConfigurationException] (KAIT-E213);
 * leave it out with [expose] or rename it on the server. Throws
 * IllegalArgumentException when [expose] names a tool the server does not
 * offer; [readOnly] names are not validated, remote errors surface as
 * [ToolException] (KAIT-E104), denials as [ToolDeniedException]
 * (KAIT-E114), and the client and [allow] may be called concurrently.
 */
@ExperimentalKaitApi
public suspend fun <C> mcpTools(
    client: Client,
    expose: Set<String>? = null,
    readOnly: Set<String> = emptySet(),
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision =
        { name, _, _ ->
            ToolDecision.Deny(
                "MCP tool '$name' is not declared read-only and no allow check " +
                    "approved it; pass readOnly = setOf(\"$name\") if it has no " +
                    "side effects, or an allow check that approves the call.",
            )
        },
): List<Tool> = mcpTools(ClientToolCaller(client), expose, readOnly, allow)

internal suspend fun <C> mcpTools(
    caller: McpToolCaller,
    expose: Set<String>?,
    readOnly: Set<String>,
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision,
): List<Tool> {
    val discovered = caller.listTools()
    val selected = if (expose == null) discovered else discovered.filter { it.name in expose }
    val missing = expose.orEmpty() - discovered.map { it.name }.toSet()
    require(missing.isEmpty()) {
        "MCP server does not offer tool(s) ${missing.sorted()}; " +
            "available: ${discovered.map { it.name }.sorted()}. Fix expose or the server."
    }
    val builder = ToolsBuilder<C>()
    for (remote in selected) importing(remote.name) {
        val writes = remote.name !in readOnly
        @OptIn(ExperimentalKaitApi::class)
        builder.externalTool(
            name = remote.name,
            description = remote.description ?: remote.title ?: remote.name,
            parameters = remote.inputSchema.toJsonSchema(),
            writes = writes,
            allow = if (!writes) null else { arguments, context ->
                allow(remote.name, arguments, context)
            },
        ) { arguments, _, _ ->
            val result = caller.callTool(remote.name, arguments)
            val text = result.content.filterIsInstance<TextContent>()
                .joinToString("\n") { it.text }
                .ifBlank { result.structuredContent?.toString() ?: "" }
            if (result.isError == true) {
                throw ToolException(
                    remote.name,
                    text.ifBlank { "MCP tool '${remote.name}' reported an error." },
                )
            }
            text
        }
    }
    return builder.build()
}

private inline fun importing(name: String, register: () -> Unit) {
    try {
        register()
    } catch (e: KaitConfigurationException) {
        if (e.code != "KAIT-E213") throw e
        throw KaitConfigurationException(
            e.code,
            "MCP server tool '$name' cannot be imported: its name does not match Kait's tool " +
                "name rule ^[a-zA-Z0-9_-]{1,64}$ (ASCII letters, digits, underscore and hyphen, " +
                "1 to 64 characters), chosen so a tool registers the same way on every provider. " +
                "Leave it out with expose = setOf(...) naming only the tools you need, or rename " +
                "it on the server.",
            e,
        )
    }
}

/**
 * Exports Kait tools defined with the usual [ToolsBuilder] DSL on this MCP
 * [Server], so external MCP clients can call them. Write tools keep their
 * required allow check: a denied call returns an MCP error result and the
 * handler never runs; a write without a declared idempotency key gets a
 * new key on every call. [context] is supplied by your server code, never by
 * the remote caller. [context] is one instance shared by concurrent
 * calls; handler failures return MCP error results, cancellation
 * propagates, and invalid tool registration throws at setup.
 */
@ExperimentalKaitApi
public fun <C> Server.kaitTools(context: C, block: ToolsBuilder<C>.() -> Unit) {
    val builder = ToolsBuilder<C>()
    builder.block()
    for (tool in builder.buildManaged()) {
        addTool(
            io.modelcontextprotocol.kotlin.sdk.types.Tool(
                name = tool.name,
                inputSchema = tool.parameters.toToolSchema(),
                description = tool.description,
            ),
        ) { request ->
            val arguments = request.arguments ?: JsonObject(emptyMap())
            try {
                CallToolResult(
                    content = listOf(TextContent(tool.call(arguments, context))),
                    isError = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallToolResult(
                    content = listOf(
                        TextContent(e.message ?: "Tool '${tool.name}' failed."),
                    ),
                    isError = true,
                )
            }
        }
    }
}

private fun ToolSchema.toJsonSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    properties?.let { put("properties", it) }
    required?.takeIf { it.isNotEmpty() }?.let { names ->
        put("required", JsonArray(names.map { JsonPrimitive(it) }))
    }
    defs?.let { put("\$defs", it) }
}

private fun JsonObject.toToolSchema(): ToolSchema = ToolSchema(
    properties = this["properties"] as? JsonObject,
    required = (this["required"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.content },
    defs = this["\$defs"] as? JsonObject,
)
