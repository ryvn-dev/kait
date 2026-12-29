@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.mcp

import dev.ryvn.kait.ContentPart
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.NextToolCall
import dev.ryvn.kait.TextContentPart
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolOrigin
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteRepeat
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.shared.DEFAULT_REQUEST_TIMEOUT
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.ResultMeta
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

internal interface McpToolCaller {
    suspend fun listTools(): List<McpTool>
    suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult
}

private const val MAX_TOOL_LIST_PAGES = 100

/** Request `_meta` key under which an imported write sends its Kait idempotency key. */
internal const val IDEMPOTENCY_KEY_META: String = "dev.ryvn.kait/idempotencyKey"

/** The keys [sentKey] makes; an exported write takes no other value as a received key. */
private val sentKeyForm = Regex("sha256:[0-9a-f]{64}")

/** Result `_meta` key under which an exported write that may have taken effect says [UNKNOWN_OUTCOME]. */
internal const val OUTCOME_META: String = "dev.ryvn.kait/outcome"

/**
 * The `_meta` key of a result under which an exported tool names the call that reads on, as an object with `toolName`
 * and `arguments`; the text says the same in a sentence, for a client that does not read the key.
 */
internal const val NEXT_META: String = "dev.ryvn.kait/next"

private val UNKNOWN_OUTCOME = JsonPrimitive("unknown")

private class ClientToolCaller(private val client: Client, callTimeout: Duration? = null) : McpToolCaller {
    private val limit: Duration = callTimeout?.let(::validCallTimeout) ?: DEFAULT_REQUEST_TIMEOUT

    override suspend fun listTools(): List<McpTool> {
        val tools = mutableListOf<McpTool>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_TOOL_LIST_PAGES) {
            // The first page is asked for with empty params, not without: a server on MCP Kotlin SDK 0.2.0 or 0.3.0
            // answers a tools/list that has no params with an empty result.
            val request = ListToolsRequest(PaginatedRequestParams(cursor = cursor))
            if (client.transport == null) {
                throw ToolException(
                    "tools/list",
                    "MCP server's tools could not be listed: the MCP client is not connected. Call " +
                        "client.connect(transport) before mcpTools or pinnedMcpTools, and import again after a reconnect.",
                )
            }
            val page = try {
                client.listTools(request)
            } catch (e: McpException) {
                throw ToolException(
                    "tools/list",
                    "MCP server's tools could not be listed: MCP error ${e.code}: ${quoted(e.message.orEmpty())}. Check " +
                        "that the server is running and can be reached, then import again.",
                    e,
                )
            }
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

    override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
        // Looked at before the SDK is called, and never read from what the SDK throws afterwards: only so is it a fact
        // Kait holds itself that this request was not sent.
        if (client.transport == null) throw NotConnected()
        val request = CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = JsonObject(arguments.mapValues { numbersAsWritten(it.value) }),
                meta = idempotencyKey?.let { key -> RequestMeta(buildJsonObject { put(IDEMPOTENCY_KEY_META, key) }) },
            ),
        )
        val context = currentCoroutineContext()
        context.ensureActive()
        // The SDK returns from a call it gave up only once its notifications/cancelled is sent, which a server that hangs
        // never takes. So it runs beside the caller, which stops waiting by its own clock.
        val call = CoroutineScope(context.minusKey(Job)).async(start = CoroutineStart.UNDISPATCHED) {
            client.callTool(request, RequestOptions(timeout = limit))
        }
        try {
            withTimeoutOrNull(limit) { call.await() }?.let { return it }
        } catch (e: CancellationException) {
            call.cancel(e)
            throw e
        } catch (e: McpException) {
            throw if (e.isHttpClientLimit()) EndedByHttpClient(limit, e) else e
        }
        val expired = "Request timed out"
        call.cancel(CancellationException(expired))
        throw McpException(RPCError.ErrorCode.REQUEST_TIMEOUT, expired)
    }
}

/** The client had no transport when a call was about to be made, so Kait did not make it and nothing was sent. */
private class NotConnected : Exception("Not connected")

/** The HTTP client under the MCP transport ended the call at a time limit of its own, before [callTimeout]. */
private class EndedByHttpClient(val callTimeout: Duration, val error: McpException) : Exception(error)

/** [element] with each number as it was written, so the server gets the 19.90 a person approved and not 19.9. */
@OptIn(ExperimentalSerializationApi::class)
private fun numbersAsWritten(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { numbersAsWritten(it.value) })
    is JsonArray -> JsonArray(element.map(::numbersAsWritten))
    is JsonPrimitive -> if (!element.isString && jsonNumber.matches(element.content)) JsonUnquotedLiteral(element.content) else element
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

private fun validCallTimeout(timeout: Duration): Duration {
    if (timeout in CALL_TIMEOUTS) return timeout
    throw KaitConfigurationException(
        "KAIT-E216",
        "callTimeout must be from 1 millisecond to 24 hours, or null to keep the MCP SDK's own limit of 60 seconds, but " +
            "was $timeout. No tool was imported.",
    )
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
 * Imported writes are registered with [WriteRepeat.NewWrite], unless
 * [idempotencyKeys] names them: a write call sends
 * `sha256:` and the hex SHA-256 of its operation id as its Kait idempotency
 * key, in the `tools/call` request's `_meta` under
 * `dev.ryvn.kait/idempotencyKey`, a Kait convention, not part of MCP. The
 * hash keeps the run id, which can name the user and tenant, from the
 * server, and is the same on every replay. A new run id is a new key, so
 * the server can deduplicate only a replay of the same run, and only if it
 * reads that key; a tool exported with [kaitTools] does. Read calls send none.
 * An error result of a write whose `_meta` has `dev.ryvn.kait/outcome` =
 * `unknown`, as [kaitTools] sends it when the write may have taken effect,
 * throws [UnknownToolOutcomeException] (KAIT-E123) with the key that was sent
 * as its `intentId`.
 * A result whose `_meta` names a next call of the same tool under `dev.ryvn.kait/next`, as [kaitTools] sends it, gives
 * that call as [ToolContent.next], so the tool pages as it does where it is defined; a call of another tool is not taken.
 *
 * [approval] makes a person approve the calls of the writes it returns a [ToolApproval] for. It is asked once for every
 * imported tool, while importing; null, for that tool or as the parameter, asks no one, and an approval for a [readOnly]
 * name throws [KaitConfigurationException] (KAIT-E211). Build it with `requireApproval`, in scope there, whose functions
 * get the call's arguments as a [JsonObject]. [allow] still decides first and denies by default. A turn of `start`,
 * `resume` or `streamTurn` pauses for the approval; `invoke` and `stream` refuse it (KAIT-E135).
 *
 * [callTimeout] is how long each `tools/call` waits for the server's answer, not counting the wait for a person. It is
 * from 1 millisecond to 24 hours, else [KaitConfigurationException] (KAIT-E216); null keeps the MCP SDK's own limit, 60
 * seconds. A read that runs over fails, and a write that runs over ends with an unknown outcome (KAIT-E123), because the
 * server may still carry it out. The agent's `toolCallTimeout` and run timeout still apply, and listing the tools keeps
 * the SDK's limit. At each of these limits, and when its caller is cancelled, the call ends at once, whether or not the
 * server still answers, and the server is sent a cancellation. An HTTP client can have a shorter limit of its own, 15
 * seconds on Ktor's CIO engine: build it with [kaitMcpTimeouts].
 *
 * MCP does not say that an error result means that nothing happened. By default Kait takes it so, and the write ends
 * failed. Name in [unknownOnError] the writes of a server that can answer with an error after the write took effect: each
 * such result then leaves the outcome unknown (KAIT-E123), with the server's words in the exception. A name that is not an
 * imported write throws [KaitConfigurationException] (KAIT-E211).
 *
 * [idempotencyKeys] gives a write a key of its own, by tool name: a function that makes the key from the call's arguments
 * and the context, as the `idempotencyKey` of a `writeTool` does, for example `"refund:$tenant:$order"`. The server is then
 * sent the hash of that key, the same in every turn that asks for the same operation. And a turn of `start`, `resume` or
 * `streamTurn` does not call the server while a call of this tool under this key, from an earlier model step or in another
 * run, has an unknown outcome that nobody settled. The hash does not hide a key that can be guessed. A name that is not an imported write throws
 * [KaitConfigurationException] (KAIT-E211).
 */
@ExperimentalKaitApi
public suspend fun <C> mcpTools(
    client: Client,
    expose: Set<String>? = null,
    readOnly: Set<String> = emptySet(),
    approval: (ToolsBuilder<C>.(toolName: String) -> ToolApproval<JsonObject, C>?)? = null,
    callTimeout: Duration? = null,
    unknownOnError: Set<String> = emptySet(),
    idempotencyKeys: Map<String, (arguments: JsonObject, context: C) -> String> = emptyMap(),
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision =
        { name, _, _ -> notApproved(name) },
): List<Tool> = mcpTools(ClientToolCaller(client, callTimeout), expose, readOnly, approval, unknownOnError, idempotencyKeys, allow)

internal suspend fun <C> mcpTools(
    caller: McpToolCaller,
    expose: Set<String>?,
    readOnly: Set<String>,
    approval: (ToolsBuilder<C>.(toolName: String) -> ToolApproval<JsonObject, C>?)? = null,
    unknownOnError: Set<String> = emptySet(),
    idempotencyKeys: Map<String, (JsonObject, C) -> String> = emptyMap(),
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision,
): List<Tool> {
    val discovered = caller.listTools()
    val selected = if (expose == null) discovered else discovered.filter { it.name in expose }
    val missing = expose.orEmpty() - discovered.map { it.name }.toSet()
    require(missing.isEmpty()) {
        "MCP server does not offer tool(s) ${missing.sorted()}; " +
            "available: ${discovered.map { it.name }.sorted()}. Fix expose or the server."
    }
    return register(caller, selected, readOnly, approval, unknownOnError.toSet(), idempotencyKeys.toMap(), allow)
}

/**
 * Imports the tools named in [pins], and only those, as [mcpTools] does, after checking that the server still
 * describes each one with the text a person reviewed.
 *
 * A pin is `sha256:` and the 64 lowercase hex digits of the SHA-256 of that text in UTF-8, the ones
 * `printf %s "$description" | sha256sum` prints. The text is what the model will read, [Tool.description]: the
 * server's description, or the tool's title or name when it sends none. It is compared byte for byte, with nothing
 * trimmed or normalized, so a changed space, letter case or line ending is another description. The server's list is
 * read once, and every pin is checked before any tool is built: a pin that is malformed or does not match, a pinned
 * tool the server lacks or offers twice, an empty [pins], or a [readOnly] name without a pin throws
 * [KaitConfigurationException] (KAIT-E229) and imports nothing. The message names your tool names, never the
 * server's text or its digest, so the way to a new pin goes through reading the description.
 *
 * A pin is not an approval: a tool outside [readOnly] stays a write tool gated by [allow], which denies by default.
 * A pin covers the description only, not the tool's input schema, what the server does when called, or a change the
 * server makes after this call; call this again to check again, and tools imported earlier stay as they were. Names,
 * pagination, [idempotencyKeys], remote errors, [approval], [callTimeout] and [unknownOnError] are as in [mcpTools].
 */
@ExperimentalKaitApi
public suspend fun <C> pinnedMcpTools(
    client: Client,
    pins: Map<String, String>,
    readOnly: Set<String> = emptySet(),
    approval: (ToolsBuilder<C>.(toolName: String) -> ToolApproval<JsonObject, C>?)? = null,
    callTimeout: Duration? = null,
    unknownOnError: Set<String> = emptySet(),
    idempotencyKeys: Map<String, (arguments: JsonObject, context: C) -> String> = emptyMap(),
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision =
        { name, _, _ -> notApproved(name) },
): List<Tool> = pinnedMcpTools(ClientToolCaller(client, callTimeout), pins, readOnly, approval, unknownOnError, idempotencyKeys, allow)

internal suspend fun <C> pinnedMcpTools(
    caller: McpToolCaller,
    pins: Map<String, String>,
    readOnly: Set<String>,
    approval: (ToolsBuilder<C>.(toolName: String) -> ToolApproval<JsonObject, C>?)? = null,
    unknownOnError: Set<String> = emptySet(),
    idempotencyKeys: Map<String, (JsonObject, C) -> String> = emptyMap(),
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision,
): List<Tool> {
    val declaredReadOnly = readOnly.toSet()
    val reviewed = DescriptionPins(pins.toMap(), declaredReadOnly)
    val selected = reviewed.select(caller.listTools().toList())
    return register(caller, selected, declaredReadOnly, approval, unknownOnError.toSet(), idempotencyKeys.toMap(), allow)
}

private fun notApproved(name: String): ToolDecision = ToolDecision.Deny(
    "MCP tool '$name' is not declared read-only and no allow check " +
        "approved it; pass readOnly = setOf(\"$name\") if it has no " +
        "side effects, or an allow check that approves the call.",
)

/** The description an imported tool shows the model: the server's, or the tool's title or name when it sends none. */
internal val McpTool.effectiveDescription: String get() = description ?: title ?: name

private const val MAX_PEER_TEXT = 300

/**
 * [text] of a peer as one quoted line of at most [MAX_PEER_TEXT] of its characters, with how many were left out: quotes,
 * backslashes and every control, format and line-separator character are written as escapes, so that it cannot end the
 * quotation, start a line or reorder what is shown.
 */
private fun quoted(text: String): String {
    var kept = text.take(MAX_PEER_TEXT)
    if (kept.length < text.length && kept.last().isHighSurrogate()) kept = kept.dropLast(1)
    val shown = buildString {
        append('"')
        for (char in kept) when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char == '\n' -> append("\\n")
            char.isISOControl() || char.category in ESCAPED -> append("\\u").append(char.code.toString(16).padStart(4, '0'))
            else -> append(char)
        }
        append('"')
    }
    return if (kept.length == text.length) shown else "$shown and ${text.length - kept.length} more characters"
}

private val ESCAPED = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

/** Registers [selected] tools, in that order, as gated Kait tools; asks the server for nothing. */
private fun <C> register(
    caller: McpToolCaller,
    selected: List<McpTool>,
    readOnly: Set<String>,
    approval: (ToolsBuilder<C>.(toolName: String) -> ToolApproval<JsonObject, C>?)?,
    unknownOnError: Set<String>,
    idempotencyKeys: Map<String, (JsonObject, C) -> String>,
    allow: suspend (name: String, arguments: JsonObject, context: C) -> ToolDecision,
): List<Tool> {
    val importedWrites = selected.map { it.name }.toSet() - readOnly
    for ((parameter, named) in listOf("unknownOnError" to unknownOnError, "idempotencyKeys" to idempotencyKeys.keys)) {
        val noWrites = named - importedWrites
        if (noWrites.isNotEmpty()) {
            throw KaitConfigurationException(
                "KAIT-E211",
                "$parameter names ${noWrites.sorted()}, which are no imported writes, so no tool was imported. The imported writes " +
                    "are ${importedWrites.sorted()}: correct the name, or take it out of readOnly if the tool writes.",
            )
        }
    }
    val builder = ToolsBuilder<C>()
    for (remote in selected) importing(remote.name) {
        val writes = remote.name !in readOnly
        val description = remote.effectiveDescription
        val parameters = remote.inputSchema.toJsonSchema()
        val call: suspend (JsonObject, C, String) -> ToolContent = { arguments, _, key ->
            val sent = if (writes) sentKey(key) else null
            val result = try {
                caller.callTool(remote.name, arguments, idempotencyKey = sent)
            } catch (e: NotConnected) {
                // The one case where a write is known to have had no effect: Kait itself did not call the server.
                if (sent != null) {
                    throw ToolException(
                        remote.name,
                        "MCP tool '${remote.name}' was not called: the MCP client is not connected, so nothing was sent " +
                            "to the server. Calling the tool again is a new call.",
                        e,
                    )
                }
                val said = "MCP error ${RPCError.ErrorCode.CONNECTION_CLOSED}: ${quoted(e.message.orEmpty())}"
                throw ToolException(remote.name, "MCP tool '${remote.name}' failed with $said.", e)
            } catch (e: EndedByHttpClient) {
                val said = "The HTTP client of the MCP connection ended the call at its own time limit, before callTimeout " +
                    "(${e.callTimeout}). Build that HttpClient with kaitMcpTimeouts(longest = callTimeout)."
                if (sent == null) throw ToolException(remote.name, "MCP tool '${remote.name}' failed. $said", e.error)
                val unknown = UnknownToolOutcomeException(remote.name, sent).message
                throw UnknownToolOutcomeException(remote.name, sent, "$unknown $said", e.error)
            } catch (e: McpException) {
                // The peer's words are told, and decide nothing: a write stays unknown whatever they say.
                val said = "MCP error ${e.code}: ${quoted(e.message.orEmpty())}"
                if (sent == null) throw ToolException(remote.name, "MCP tool '${remote.name}' failed with $said.", e)
                val unknown = UnknownToolOutcomeException(remote.name, sent).message
                throw UnknownToolOutcomeException(remote.name, sent, "$unknown The request ended with $said.", e)
            }
            if (result.isError == true) {
                if (sent != null && result.meta?.get(OUTCOME_META) == UNKNOWN_OUTCOME) throw UnknownToolOutcomeException(remote.name, sent)
                val said = result.modelText(ifNone = "MCP tool '${remote.name}' reported an error.")
                if (sent != null && remote.name in unknownOnError) {
                    val unknown = UnknownToolOutcomeException(remote.name, sent).message
                    throw UnknownToolOutcomeException(remote.name, sent, "$unknown The server answered with an error: ${quoted(said)}.")
                }
                throw ToolException(remote.name, said)
            }
            // The server names the call, and only one of the tool that answered is taken: a result does not send the model to another tool in Kait's words.
            val next = result.nextCall()?.takeIf { it.toolName == remote.name }
            if (next == null) ToolContent(result.modelText()) else ToolContent(result.modelText(saidOnce = readOn(next))).withNext(next)
        }
        val asked = approval?.invoke(builder, remote.name)
        val allowed: suspend (JsonObject, C) -> ToolDecision = { arguments, context -> allow(remote.name, arguments, context) }
        val keyOf = idempotencyKeys[remote.name]
        when {
            !writes -> builder.externalContentTool(remote.name, description, parameters, writes = false, approval = asked, handler = call)
            keyOf != null -> builder.externalContentTool(
                remote.name, description, parameters, allow = allowed, idempotencyKey = keyOf, approval = asked, handler = call,
            )
            else -> builder.externalContentTool(
                remote.name, description, parameters, allow = allowed, repeat = WriteRepeat.NewWrite, approval = asked, handler = call,
            )
        }
    }
    return builder.build().map { it.withOrigin(ToolOrigin.Mcp) }
}

/**
 * What the model reads of this result: its text blocks, or its structured content when they are blank and no block was
 * left out, or [ifNone], and then one line for each kind of block that is not text, in the order they came, so that a
 * dropped block shows. Structured content never stands in beside a left-out block, which it may repeat, base64 and all:
 * it is left out too, and a line says so. [saidOnce] is the sentence on the next call at the end of the first text block,
 * which is left out here because the agent says it again from [ToolContent.next].
 */
private fun CallToolResult.modelText(ifNone: String = "", saidOnce: String? = null): String {
    val dropped = content.filter { it !is TextContent }.map { "[${it.kind()} content not shown]" }.distinct()
    val texts = content.filterIsInstance<TextContent>().map { it.text }
    val first = texts.firstOrNull()?.takeIf { saidOnce != null && it.endsWith(saidOnce) }?.removeSuffix(saidOnce!!)?.removeSuffix("\n\n")
    val written = (if (first == null) texts else listOf(first).filter { it.isNotEmpty() } + texts.drop(1)).joinToString("\n")
    val withheld = written.isBlank() && dropped.isNotEmpty() && structuredContent != null
    val text = written
        .ifBlank { if (dropped.isEmpty()) structuredContent?.toString().orEmpty() else "" }
        .ifBlank { ifNone }
    val notShown = if (withheld) dropped + "[structured content not shown]" else dropped
    return (listOf(text).filter { it.isNotEmpty() || notShown.isEmpty() } + notShown).joinToString("\n")
}

/** The call a result names under [NEXT_META], or null when it names none or the key does not hold one. */
private fun CallToolResult.nextCall(): NextToolCall? {
    val named = meta?.get(NEXT_META) as? JsonObject ?: return null
    val toolName = (named["toolName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return null
    return NextToolCall(toolName, named["arguments"] as? JsonObject ?: return null)
}

/** The sentence an agent ends a tool's text with for [next], word for word. */
private fun readOn(next: NextToolCall): String = "[There is more. To read on, call '${next.toolName}' with ${next.arguments}.]"

/**
 * What an MCP client is sent of this content. The first text block is the text, then one line that names every part
 * that is not text, which is not sent, then the sentence on the next call; each text part is a block of its own, in
 * order. The next call is also data under [NEXT_META]. Artifacts are for the application that owns the tool and are
 * not sent.
 */
private fun ToolContent.exported(): CallToolResult {
    val notSent = parts.filter { it !is TextContentPart }.map { it.named() }
    val lines = listOfNotNull(
        text.takeIf { it.isNotEmpty() },
        notSent.takeIf { it.isNotEmpty() }?.let { "[Not sent over MCP: ${it.joinToString("; ")}]" },
        next?.let(::readOn),
    )
    return CallToolResult(
        content = listOf(TextContent(lines.joinToString("\n\n"))) + parts.filterIsInstance<TextContentPart>().map { TextContent(it.text) },
        isError = false,
        meta = next?.let { call ->
            ResultMeta(
                buildJsonObject {
                    put(NEXT_META, buildJsonObject { put("toolName", call.toolName); put("arguments", call.arguments) })
                },
            )
        },
    )
}

private fun ContentPart.named(): String =
    if (this is FileContentPart) "file${name?.let { " $it" }.orEmpty()}, $mediaType, $bytes bytes" else "a part of type '$type'"

private fun ContentBlock.kind(): String = when (this) {
    is ImageContent -> mimeType.takeIf(MEDIA_TYPE::matches) ?: "image"
    is AudioContent -> mimeType.takeIf(MEDIA_TYPE::matches) ?: "audio"
    is EmbeddedResource, is ResourceLink -> "resource"
    else -> type.value
}

// The server chose the text, so only what looks like a media type is repeated to the model.
private val MEDIA_TYPE = Regex("[A-Za-z0-9.+-]{1,64}/[A-Za-z0-9.+-]{1,64}")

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
 * handler never runs. A write declared with [WriteRepeat.NewWrite] gets
 * `<name>:` and the key the request carries in its `_meta` under
 * `dev.ryvn.kait/idempotencyKey`, when that is `sha256:` and 64 lowercase hex
 * digits, the form [mcpTools] sends; without one, or with any other value, it
 * gets a new key on every call. The caller chooses that key and Kait does not
 * check it, and all clients of one server share one key space: a client that
 * sends another's key names the other's write. Where that matters, declare an
 * `idempotencyKey` function, which always wins over a received key. One fixed
 * [context], supplied by your server code
 * and never by the remote caller, serves every client and every concurrent
 * call: it does not identify the client, so allow checks cannot tell
 * clients apart through it. An agent's restrictTools rules do not run.
 * A denial and a [ToolException] return their message as an MCP error
 * result. Any other exception returns the fixed text
 * `Tool '<name>' failed.`, with the code of a [KaitException] and never its
 * message, which can carry a host, a path or a provider's text; for a write
 * whose handler started, the text is the sentence an agent's model reads of
 * such a write, without the code, and the result's `_meta` has
 * `dev.ryvn.kait/outcome` = `unknown`, a Kait convention, not part of MCP,
 * by which [mcpTools] keeps the write unknown on its side. Arguments
 * over 1048576 characters or 64 levels of nesting are refused (KAIT-E142).
 * Cancellation propagates, and invalid tool registration throws at setup.
 * Each tool's `readOnlyHint` is true for a read tool and false for a write.
 * Of a [ToolContent] a client is sent the text, whole: an agent's `maxToolOutputChars` is not applied here. Each text
 * part is a text block of its own. Any other part, a file included, is not sent and is named in one line of the text.
 * A next call is told in the sentence an agent ends the text with, and is data under `_meta` key
 * `dev.ryvn.kait/next` (`toolName`, `arguments`), a Kait convention that [mcpTools] reads back. Artifacts are not
 * sent: they are for the application that owns the tool, and nothing in a result keeps them from a client's model.
 * A tool declared with `requireApproval` cannot wait for a person here, so it
 * throws [KaitConfigurationException] (KAIT-E135) and no tool is exported. So
 * does one with a limit over every run (`limitTotal`, KAIT-E248): a call here
 * has no step to count it in.
 */
@ExperimentalKaitApi
public fun <C> Server.kaitTools(context: C, block: ToolsBuilder<C>.() -> Unit) {
    val builder = ToolsBuilder<C>()
    builder.block()
    val tools = builder.build()
    tools.firstOrNull { it.approval != null }?.let { throw approvalNotExported(it.name) }
    tools.firstOrNull { it.limits.isNotEmpty() }?.let { throw limitNotExported(it.name) }
    for (tool in tools) {
        addTool(
            io.modelcontextprotocol.kotlin.sdk.types.Tool(
                name = tool.name,
                inputSchema = tool.parameters.toToolSchema(),
                description = tool.description,
                annotations = ToolAnnotations(readOnlyHint = !tool.writes),
            ),
        ) { request ->
            val arguments = request.arguments ?: JsonObject(emptyMap())
            try {
                tool.callOnce(arguments, context, request.receivedKey()).exported()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val explained = e is ToolException || e is ToolDeniedException
                // Only these three say that a write took no effect, its check having refused it or its handler.
                val unknown = tool.writes && !explained && e !is KaitConfigurationException
                val code = (e as? KaitException)?.let { " (${it.code})" }.orEmpty()
                val text = when {
                    explained -> e.message
                    unknown -> UnknownToolOutcomeException(tool.name, "").forTheModel
                    else -> "Tool '${tool.name}' failed$code."
                }
                CallToolResult(
                    content = listOf(TextContent(text ?: "Tool '${tool.name}' failed.")),
                    isError = true,
                    meta = if (unknown) ResultMeta(buildJsonObject { put(OUTCOME_META, UNKNOWN_OUTCOME) }) else null,
                )
            }
        }
    }
}

/**
 * Runs this tool's checks and then its handler once, under the key the tool declares, or for a write without one under
 * [receivedKey] behind the tool's name, so that one key sent to two tools is two operations; else under a new key.
 */
private suspend fun Tool.callOnce(arguments: JsonObject, context: Any?, receivedKey: String?): ToolContent =
    when (val admission = admit(arguments, context)) {
        is ToolAdmission.Denied -> throw admission.error
        is ToolAdmission.NeedsApproval -> throw approvalNotExported(name)
        is ToolAdmission.Admitted -> {
            currentCoroutineContext().ensureActive()
            admission.executeForContent(
                admission.declaredIdempotencyKey
                    ?: receivedKey?.takeIf { writes }?.let { "$name:$it" }
                    ?: "external:$name:${UUID.randomUUID()}",
            )
        }
    }

/** The idempotency key this request carries in the form [sentKey] makes, or null. */
private fun CallToolRequest.receivedKey(): String? =
    (meta?.get(IDEMPOTENCY_KEY_META) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(sentKeyForm::matches)

private fun approvalNotExported(toolName: String) = KaitConfigurationException(
    "KAIT-E135",
    "Tool '$toolName' needs a person's approval (declared with requireApproval), and an MCP server cannot " +
        "pause a call for one, so kaitTools exported no tool. Leave it out of kaitTools and run it in an " +
        "agent's turn (agent.start and agent.resume), or export it without requireApproval and let its allow " +
        "check decide.",
)

private fun limitNotExported(toolName: String) = KaitConfigurationException(
    "KAIT-E248",
    "Tool '$toolName' has a limit over every run (declared with limitTotal), and a call to an MCP server has no step to " +
        "count it in, so kaitTools exported no tool. Leave it out of kaitTools and run it in an agent's turn " +
        "(agent.start and agent.resume), or export it without limits and keep the total in the system it writes to.",
)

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

/** The idempotency key a write sends to an MCP server: a SHA-256 of [operationKey], which can carry user and tenant ids. */
internal fun sentKey(operationKey: String): String =
    "sha256:" + MessageDigest.getInstance("SHA-256").digest(operationKey.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
