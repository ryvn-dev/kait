package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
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

private class ClientToolCaller(private val client: Client) : McpToolCaller {
    override suspend fun listTools(): List<McpTool> =
        client.listTools(ListToolsRequest()).tools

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
 * limits which server tools are imported at all.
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

/** Adds previously built tools, for example imported MCP tools. */
@ExperimentalKaitApi
public fun <C> ToolsBuilder<C>.addAll(tools: List<Tool>) {
    tools.forEach { add(it) }
}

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
    for (remote in selected) {
        val writes = remote.name !in readOnly
        builder.register(
            Tool(
                name = remote.name,
                description = remote.description ?: remote.title ?: remote.name,
                parameters = remote.inputSchema.toJsonSchema(),
                writes = writes,
                hasAllow = writes,
                guard = if (!writes) null else { arguments, context ->
                    @Suppress("UNCHECKED_CAST")
                    val decision = try {
                        allow(remote.name, arguments, context as C)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolDecision.Deny(
                            "allow check failed (${e.message ?: e.javaClass.simpleName}); " +
                                "MCP write tools fail closed",
                        )
                    }
                    when (decision) {
                        ToolDecision.Allow -> null
                        is ToolDecision.Deny -> ToolDeniedException(remote.name, decision.reason)
                    }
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
            },
        )
    }
    return builder.build()
}

/**
 * Exports Kait tools defined with the usual [ToolsBuilder] DSL on this MCP
 * [Server], so external MCP clients can call them. Write tools keep their
 * required allow check: a denied call returns an MCP error result and the
 * handler never runs. [context] is supplied by your server code, never by
 * the remote caller.
 */
@ExperimentalKaitApi
public fun <C> Server.kaitTools(context: C, block: ToolsBuilder<C>.() -> Unit) {
    val builder = ToolsBuilder<C>()
    builder.block()
    for (tool in builder.build()) {
        addTool(
            io.modelcontextprotocol.kotlin.sdk.types.Tool(
                name = tool.name,
                inputSchema = tool.parameters.toToolSchema(),
                description = tool.description,
            ),
        ) { request ->
            val arguments = request.arguments ?: JsonObject(emptyMap())
            try {
                tool.guard?.invoke(arguments, context)?.let { throw it }
                val key = tool.idempotencyKeyOf?.invoke(arguments, context)
                    ?: "mcp:${tool.name}"
                CallToolResult(
                    content = listOf(TextContent(tool.execute(arguments, context, key))),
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
