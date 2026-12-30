@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunEventGapException
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Usage
import dev.ryvn.kait.WriteCallRecorder
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Serves the agent set in `install(Kait) { ... }` at `POST [path]`, which answers with one JSON body, and at
 * `POST [path]/stream`, which sends server-sent events; [path] defaults to `/chat`. Call it inside your
 * `authenticate { }` block. Both routes answer 415 unless the request's Content-Type is `application/json`, the stream
 * sends a heartbeat comment every [KaitConfig.heartbeatInterval] (15 seconds by default), and a client that
 * disconnects cancels the run.
 *
 * The body is `{"message": "...", "conversationId": "..."}`. The conversation id only selects a conversation of the
 * authenticated principal, never who is asking: without a principal the answer is 401, unless
 * [KaitConfig.allowAnonymous] is set. Left out, the request keeps no history; sent to an agent without a checkpointer, it
 * fails with KAIT-E210. Once a write tool ran in the request, no failure is marked retryable. Every request starts a new
 * run, so a client that sends one again can repeat its writes.
 *
 * Throws KaitConfigurationException (KAIT-E226) at registration when the plugin, agent,
 * or principal resolver is missing or [path] is invalid.
 */
public fun Route.kaitAgent(path: String = "/chat") {
    val runtime = kaitRuntime()
    val handler = runtime.handler ?: registrationError {
        "kaitAgent(\"$path\") has no agent: set agent = createAgent { ... } or " +
            "agentWithContext(agent) { call -> ... } inside install(Kait) { ... }, " +
            "or pass an agent to kaitAgent(agent, path)."
    }
    registerKaitRoutes(path, runtime, handler)
}

/**
 * Serves [agent] at `POST [path]` (one JSON answer) and `POST [path]/stream` (server-sent events) with the installed
 * principal resolver and SSE settings; [path] defaults to `/chat`. Call it inside your `authenticate { }` block. Both
 * routes answer 415 unless the request's Content-Type is `application/json`, and a client that disconnects cancels the
 * run. The request body, conversations, principals and retries are as for the `kaitAgent` that takes only a path.
 * Throws KaitConfigurationException (KAIT-E226) at registration when the plugin or principal resolver is missing or
 * [path] is invalid.
 */
public fun Route.kaitAgent(agent: SimpleAgent, path: String = "/chat") {
    registerKaitRoutes(path, kaitRuntime(), agent.toHandler())
}

/**
 * Serves a typed-context [agent] at `POST [path]` (one JSON answer) and `POST [path]/stream` (server-sent events),
 * resolving its [context] from each request; [path] defaults to `/chat`. Call it inside your `authenticate { }` block.
 * A [context] that throws answers with a 500 error response, and a client that disconnects cancels the run. The request
 * body, conversations, principals and retries are as for the `kaitAgent` that takes only a path.
 * Throws KaitConfigurationException (KAIT-E226) at registration when the plugin or principal resolver is missing or
 * [path] is invalid.
 */
public fun <C> Route.kaitAgent(
    agent: Agent<C>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/chat",
) {
    registerKaitRoutes(path, kaitRuntime(), agent.toHandler(context))
}

internal fun Route.kaitRuntime(routes: String = "kaitAgent"): KaitRuntime =
    application.attributes.getOrNull(KaitRuntimeKey) ?: registrationError {
        "$routes requires install(Kait) { ... } before routing { $routes(...) }: " +
            "install the Kait plugin first so the principal resolver and SSE settings are known."
    }

private fun Route.registerKaitRoutes(
    path: String,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    requirePrincipalResolver(runtime, "kaitAgent", path)
    val base = normalizePath(path)
    post(base.ifEmpty { "/" }) { if (requireJsonBody(call)) handleInvoke(call, runtime, handler) }
    post("$base/stream") { if (requireJsonBody(call)) handleStream(call, runtime, handler) }
}

/** Throws [KaitConfigurationException] KAIT-E226, the code of every install and route registration error. */
internal inline fun registrationError(message: () -> String): Nothing =
    throw KaitConfigurationException("KAIT-E226", message())

/** Throws [KaitConfigurationException] KAIT-E226 with [message] unless [valid]. */
internal inline fun requireRegistration(valid: Boolean, message: () -> String) {
    if (!valid) registrationError(message)
}

internal fun requirePrincipalResolver(runtime: KaitRuntime, routes: String, path: String) {
    requireRegistration(runtime.principalId != null || runtime.allowAnonymous) {
        "$routes(\"$path\") requires an authenticated principal: set " +
            "principalId = { call -> call.principal<UserIdPrincipal>()?.name } inside " +
            "install(Kait) { ... } and wrap the route in authenticate { ... }, or set " +
            "allowAnonymous = true for a local single-user app. The client-supplied " +
            "conversationId is never used as identity."
    }
}

internal fun normalizePath(path: String, routes: String = "kaitAgent", example: String = "/chat"): String {
    requireRegistration(path.startsWith("/") && path.none { it.isWhitespace() || it == '?' || it == '#' }) {
        "$routes path must start with '/' and contain no spaces, '?' or '#': " +
            "pass a path such as \"$example\" instead of \"$path\"."
    }
    return path.trimEnd('/')
}

/**
 * Namespaces a client [conversationId] under an authenticated [principalId], as the built-in routes do without the
 * plugin's `tenantOf`. A null or blank [conversationId] returns null, a stateless turn with no saved history, never a
 * shared default conversation; throws IllegalArgumentException for a blank [principalId].
 */
@ExperimentalKaitApi
public fun conversationIdFor(principalId: String, conversationId: String?): String? {
    val namespaced = principalScopedId("conversationIdFor", principalId, conversationId.orEmpty())
    return if (conversationId.isNullOrBlank()) null else namespaced
}

/**
 * Experimental: [conversationIdFor] in [tenant], as the built-in routes namespace a conversation when the plugin's
 * `tenantOf` resolves [tenant]: the same principal id in two tenants never shares a conversation. Throws
 * IllegalArgumentException for a blank [principalId] or [tenant].
 */
@ExperimentalKaitApi
public fun conversationIdFor(principalId: String, conversationId: String?, tenant: String): String? {
    requireTenant("conversationIdFor", tenant)
    return conversationIdFor(principalId, conversationId)?.let { ScopedIds.inTenant(tenant, it) }
}

internal fun requireTenant(caller: String, tenant: String) {
    require(tenant.isNotBlank()) { "$caller tenant must not be blank: pass the tenant tenantOf resolves." }
}

internal fun principalScopedId(caller: String, principalId: String, id: String): String {
    require(principalId.isNotBlank()) {
        "$caller principalId must not be blank: pass the " +
            "authenticated principal id, not an empty or missing identity."
    }
    return ScopedIds.ofPrincipal(principalId, id)
}

internal sealed interface Identified

/** The request's caller: its [principal], or a shared anonymous one, in [tenant], null without the plugin's `tenantOf`. */
internal class Caller(val principal: String, val anonymous: Boolean, val tenant: String?) : Identified {
    fun scoped(id: String): String =
        ScopedIds.inTenant(tenant, if (anonymous) ScopedIds.ofAnonymous(id) else principalScopedId("conversationIdFor", principal, id))
}

internal sealed interface Prepared {
    data class Ready(val request: ChatRequest, val conversationId: String?, val caller: Caller) : Prepared
}

internal data class Rejected(val status: HttpStatusCode, val error: KaitErrorResponse) : Prepared, Identified

/**
 * What [resolve] returns, a resolver of the application that [name] names. Cut off by a time limit or a cancelled job of
 * its own while the request goes on, it has failed as one that throws does; a cancellation of the request passes through.
 */
internal suspend inline fun <T> resolved(name: String, resolve: () -> T): T = try {
    resolve()
} catch (e: CancellationException) {
    currentCoroutineContext().ensureActive()
    throw IllegalStateException(
        "The $name resolver was cut off by a time limit or a cancelled job of its own while its request was still open, so " +
            "the request gets a 500: ${e.message}. Raise that limit, or catch it in the resolver and return a value.",
        e,
    )
}

internal suspend fun identify(call: ApplicationCall, runtime: KaitRuntime): Identified {
    val principalId = try {
        runtime.principalId?.let { resolver -> resolved("principalId") { resolver(call) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logServerFault(e, HttpStatusCode.InternalServerError, internalError(), runId = null)
        return rejected(HttpStatusCode.InternalServerError, internalError())
    }
    val anonymous = principalId.isNullOrBlank() && runtime.allowAnonymous
    val principal = when {
        !principalId.isNullOrBlank() -> principalId
        anonymous -> "anonymous"
        else -> return rejected(
            HttpStatusCode.Unauthorized,
            errorResponse("unauthorized", "Authentication is required.", retryable = false),
        )
    }
    if (principal.length > 256) {
        logServerFault("the principal resolver returned an id longer than 256 characters", internalError())
        return rejected(HttpStatusCode.InternalServerError, internalError())
    }
    val resolveTenant = runtime.tenantOf ?: return Caller(principal, anonymous, tenant = null)
    val tenant = try {
        resolved("tenantOf") { resolveTenant(call) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logServerFault(e, HttpStatusCode.InternalServerError, internalError(), runId = null)
        return rejected(HttpStatusCode.InternalServerError, internalError())
    }
    if (tenant.isNullOrBlank()) {
        return rejected(
            HttpStatusCode.Unauthorized,
            errorResponse("unauthorized", "Authentication is required.", retryable = false),
        )
    }
    if (tenant.length > 256) {
        logServerFault("the tenant resolver returned a tenant longer than 256 characters", internalError())
        return rejected(HttpStatusCode.InternalServerError, internalError())
    }
    return Caller(principal, anonymous, tenant)
}

internal suspend fun prepare(call: ApplicationCall, runtime: KaitRuntime): Prepared {
    val caller = when (val identified = identify(call, runtime)) {
        is Rejected -> return identified
        is Caller -> identified
    }
    return prepareChat(call, caller, runtime)
}

/** Reads and checks the chat request body of [call] for [caller], who was identified already, within [runtime]'s limits. */
internal suspend fun prepareChat(call: ApplicationCall, caller: Caller, runtime: KaitRuntime): Prepared {
    val body = try {
        receiveBoundedText(call, runtime.maxRequestBytes)
            ?: return rejected(HttpStatusCode.PayloadTooLarge, bodyTooLarge(runtime.maxRequestBytes))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "Request body could not be read. Send JSON such as " +
                    "{\"message\":\"...\",\"conversationId\":\"...\"}.",
                retryable = false,
            ),
        )
    }
    val request = try {
        chatRequestProblem(body)?.let { problem ->
            return rejected(HttpStatusCode.BadRequest, errorResponse("bad_request", problem, retryable = false))
        }
        kaitJson.decodeFromString<ChatRequest>(body)
    } catch (e: SerializationException) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse("bad_request", "Request body must be JSON such as $chatRequestExample.", retryable = false),
        )
    } catch (e: IllegalArgumentException) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse("bad_request", "Request body must be JSON such as $chatRequestExample.", retryable = false),
        )
    }
    if (request.message.length > runtime.maxMessageChars) {
        return rejected(HttpStatusCode.PayloadTooLarge, messageTooLong(runtime.maxMessageChars))
    }
    if (request.message.isBlank()) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "Field \"message\" must not be blank. Send a non-empty message.",
                retryable = false,
            ),
        )
    }
    val conversationId = request.conversationId
    if (conversationId != null &&
        (conversationId.length > 128 || conversationId.any { it.isISOControl() })
    ) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "Field \"conversationId\" must be at most 128 characters with no " +
                    "control characters. Send a shorter conversation id.",
                retryable = false,
            ),
        )
    }
    val suppliedConversation = conversationId?.takeIf { it.isNotBlank() }
    return Prepared.Ready(request, suppliedConversation?.let(caller::scoped), caller)
}

private const val chatRequestExample = "{\"message\":\"...\",\"conversationId\":\"...\"}"

// Names the field and the fix itself, so no serializer wording reaches the client.
private fun chatRequestProblem(body: String): String? {
    val root = try {
        kaitJson.parseToJsonElement(body)
    } catch (e: SerializationException) {
        return "Request body must be JSON such as $chatRequestExample."
    }
    if (root !is JsonObject) return "Request body must be a JSON object such as $chatRequestExample."
    val message = root["message"]
        ?: return "Field \"message\" is required. Send JSON such as $chatRequestExample."
    if (message !is JsonPrimitive || message is JsonNull || !message.isString) {
        return "Field \"message\" must be a string. Send JSON such as $chatRequestExample."
    }
    val conversationId = root["conversationId"]
    if (conversationId != null && conversationId !is JsonNull &&
        (conversationId !is JsonPrimitive || !conversationId.isString)
    ) {
        return "Field \"conversationId\" must be a string or null. Send JSON such as $chatRequestExample."
    }
    return null
}

internal fun rejected(status: HttpStatusCode, error: KaitErrorResponse): Rejected =
    Rejected(status, error)

private suspend fun handleInvoke(
    call: ApplicationCall,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    when (val prepared = prepare(call, runtime)) {
        is Rejected -> call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> {
            val writes = WritesInRequest()
            try {
                val result = withContext(writes.recorder) {
                    handler.invoke(call, prepared.request.message, prepared.conversationId)
                }
                call.respondText(
                    kaitJson.encodeToString(
                        ChatResponse(
                            result.text,
                            result.finishReason.wireName(),
                            result.usage.recordedOrNull(),
                            runId = result.runId,
                        ),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val (status, error) = kaitHttpError(e, afterWrite = writes.called)
                call.respondFailure(e, status, error)
            }
        }
    }
}

/** Learns whether the handler of a write tool was called while a request ran. */
internal class WritesInRequest {
    private val seen = java.util.concurrent.atomic.AtomicBoolean(false)
    val recorder: WriteCallRecorder = WriteCallRecorder { _, _ -> seen.set(true) }
    val called: Boolean get() = seen.get()
}

private suspend fun handleStream(
    call: ApplicationCall,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    when (val prepared = prepare(call, runtime)) {
        is Rejected -> call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> {
            val flow = try {
                handler.stream(call, prepared.request.message, prepared.conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val (status, error) = e.toHttpError()
                call.respondFailure(e, status, error)
                return
            }
            call.respondAgentSse(runtime, flow, eventIds = false)
        }
    }
}

/** Answers [flow] as SSE; a terminal `error` event names [runId], or without one the run of the last event written. */
internal suspend fun ApplicationCall.respondAgentSse(
    runtime: KaitRuntime,
    flow: Flow<AgentEvent>,
    eventIds: Boolean,
    runId: String? = null,
) {
    response.header(HttpHeaders.CacheControl, "no-cache")
    response.header("X-Accel-Buffering", "no")
    respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
        writeSse(flow, runtime.heartbeatInterval, runtime.exposeToolPayloads, eventIds, runId) { chunk ->
            writeStringUtf8(chunk)
            flush()
        }
    }
}

/** Writes [flow] as SSE (`token`, `tool_started`, `tool_finished`, `custom`, `completed`, a terminal `error` event on flow failure, heartbeats when [heartbeatInterval] is positive, null disables them); [write] is called serially, whatever it throws and cancellation propagate, and tool payloads stay hidden unless [exposeToolPayloads]. */
@ExperimentalKaitApi
public suspend fun writeAgentSse(
    flow: Flow<AgentEvent>,
    heartbeatInterval: Duration? = 15.seconds,
    exposeToolPayloads: Boolean = false,
    write: suspend (String) -> Unit,
) {
    writeSse(flow, heartbeatInterval, exposeToolPayloads, eventIds = false, write = write)
}

internal suspend fun writeSse(
    flow: Flow<AgentEvent>,
    heartbeatInterval: Duration?,
    exposeToolPayloads: Boolean,
    eventIds: Boolean,
    errorRunId: String? = null,
    write: suspend (String) -> Unit,
) {
    writeSseOf(
        flow,
        heartbeatInterval,
        { error, afterWrite -> kaitHttpError(error, afterWrite) },
        { it.runId },
        { it.toSse(exposeToolPayloads, eventIds) },
        write,
        errorRunId = errorRunId,
    )
}

/**
 * Writes [flow] as SSE, each item as [render] makes it, with heartbeats and a terminal `error` event, whose body
 * [errorOf] makes from the failure and whether a write ran, when the flow fails; the failure is logged by
 * [logServerFault] with the run id [runIdOf] read from the last item written, or [runId] before any, and the body names
 * [errorRunId], or without one that same run id. What [write] throws is the client leaving: it propagates.
 */
internal suspend fun <T> writeSseOf(
    flow: Flow<T>,
    heartbeatInterval: Duration?,
    errorOf: (Exception, Boolean) -> Pair<HttpStatusCode, KaitErrorResponse>,
    runIdOf: (T) -> String?,
    render: (T) -> String,
    write: suspend (String) -> Unit,
    runId: String? = null,
    errorRunId: String? = null,
    writes: WritesInRequest = WritesInRequest(),
) {
    val mutex = Mutex()
    suspend fun writeLocked(chunk: String) = mutex.withLock { write(chunk) }
    coroutineScope {
        writeLocked(": connected\n\n")
        val heartbeat = heartbeatInterval?.let { interval ->
            launch {
                while (true) {
                    delay(interval)
                    writeLocked(": heartbeat\n\n")
                }
            }
        }
        var lastRunId = runId
        try {
            withContext(writes.recorder) {
                flow.map { item ->
                    lastRunId = runIdOf(item)?.ifEmpty { null } ?: lastRunId
                    render(item)
                }.catch { e ->
                    // The run's failures only: what writeLocked throws in collect never reaches this block.
                    if (e is CancellationException || e !is Exception) throw e
                    val (status, body) = errorOf(e, writes.called)
                    logServerFault(e, status, body, lastRunId)
                    emit(sseEvent("error", kaitJson.encodeToString(body.inRun(errorRunId ?: lastRunId))))
                }.collect { writeLocked(it) }
            }
        } finally {
            heartbeat?.cancel()
        }
    }
}

internal fun AgentEvent.toSse(exposeToolPayloads: Boolean, eventIds: Boolean): String =
    if (eventIds) "id: $sequence\n" + toSse(exposeToolPayloads) else toSse(exposeToolPayloads)

private fun AgentEvent.toSse(exposeToolPayloads: Boolean): String = when (this) {
    is AgentEvent.Token -> sseEvent("token", kaitJson.encodeToString(ChatTokenEvent(text, runId, eventId, sequence, schemaVersion)))
    is AgentEvent.ToolStarted -> sseEvent(
        "tool_started",
        kaitJson.encodeToString(
            ChatToolStartedEvent(
                id, name, arguments.takeIf { exposeToolPayloads }?.let(::numbersAsWritten) as JsonObject?,
                runId, eventId, sequence, schemaVersion,
            ),
        ),
    )
    is AgentEvent.ToolFinished -> sseEvent(
        "tool_finished",
        kaitJson.encodeToString(
            ChatToolFinishedEvent(
                id, name, result.takeIf { exposeToolPayloads }, isError, outcome.name,
                runId, eventId, sequence, schemaVersion,
            ),
        ),
    )
    is AgentEvent.Custom -> sseEvent(
        "custom",
        kaitJson.encodeToString(
            buildJsonObject {
                put("type", type)
                put("payload", numbersAsWritten(payload))
                put("runId", runId)
                put("eventId", eventId)
                put("sequence", sequence)
                put("schemaVersion", schemaVersion)
            },
        ),
    )
    is AgentEvent.Completed -> sseEvent(
        "completed",
        kaitJson.encodeToString(
            ChatResponse(text, finishReason.wireName(), usage.recordedOrNull(), runId, eventId, sequence, schemaVersion),
        ),
    )
}

/** [element] with each number as it was written, 19.90 as 19.90, where the encoder writes the number it reads as. */
@OptIn(ExperimentalSerializationApi::class)
private fun numbersAsWritten(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { numbersAsWritten(it.value) })
    is JsonArray -> JsonArray(element.map(::numbersAsWritten))
    is JsonPrimitive -> if (!element.isString && jsonNumber.matches(element.content)) JsonUnquotedLiteral(element.content) else element
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

// A run that recorded no tokens did not learn its usage; zeros would claim it was free.
internal fun Usage.recordedOrNull(): Usage? = takeUnless { it == Usage() }

internal fun sseEvent(name: String, data: String): String = "event: $name\ndata: $data\n\n"

internal suspend fun ApplicationCall.respondError(
    status: HttpStatusCode,
    error: KaitErrorResponse,
) {
    respondText(kaitJson.encodeToString(error), ContentType.Application.Json, status)
}

/**
 * Maps a run failure to the HTTP status and structured error body the built-in routes return, keyed by the exception's
 * KAIT code; unknown failures become a generic 500 without internal detail. Returns the pair in that order, status
 * first: `val (status, body) = kaitHttpError(e)`. Never throws; rethrow CancellationException before calling, as it
 * would map to a generic 500.
 */
@ExperimentalKaitApi
public fun kaitHttpError(error: Throwable): Pair<HttpStatusCode, KaitErrorResponse> {
    if (error is KaitException) return kaitErrorByCode(error.code, error).let { (status, body) -> status to body.saying(error) }
    return HttpStatusCode.InternalServerError to internalError()
}

/**
 * [kaitHttpError] for a request in which the handler of a write tool may already have run ([afterWrite]): such a
 * failure is never marked retryable, because repeating the request could repeat the write, and its message says so,
 * whether or not the failure was retryable; status, type and code are unchanged. Learn [afterWrite] by running the
 * agent under a [WriteCallRecorder], as the built-in routes do. A false [afterWrite] maps as [kaitHttpError] does.
 */
@ExperimentalKaitApi
public fun kaitHttpError(error: Throwable, afterWrite: Boolean): Pair<HttpStatusCode, KaitErrorResponse> {
    val (status, response) = kaitHttpError(error)
    val body = response.error
    if (!afterWrite) return status to response
    return status to KaitErrorResponse(
        body.with(
            message = "${body.message} A write tool already ran in this request, so repeating it could repeat that write.",
            retryable = false,
        ),
    )
}

internal fun Throwable.toHttpError(): Pair<HttpStatusCode, KaitErrorResponse> =
    kaitHttpError(this)

private fun kaitErrorByCode(
    code: String,
    error: KaitException,
): Pair<HttpStatusCode, KaitErrorResponse> = when (code) {
    "KAIT-E302" -> HttpStatusCode.TooManyRequests to errorResponse(
        "rate_limited", "Rate limited by the model provider. Retry later.",
        retryable = true, code = code,
    )
    "KAIT-E301" -> HttpStatusCode.BadGateway to errorResponse(
        "provider_error", "The model provider request failed. Retry later.",
        retryable = error !is ProviderException || FailureRules.transient(error),
        code = code,
    )
    "KAIT-E103" -> HttpStatusCode.GatewayTimeout to errorResponse(
        "timeout",
        if ((error as? KaitTimeoutException)?.perModelCall == true) {
            "The model call timed out. Retry or send a shorter message."
        } else {
            "The agent run timed out. Retry or send a shorter message."
        },
        retryable = true, code = code,
    )
    "KAIT-E113" -> HttpStatusCode.GatewayTimeout to errorResponse(
        "tool_timeout", "A tool timed out. Retry or simplify the request.",
        retryable = true, code = code,
    )
    "KAIT-E101" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "limit_exceeded", "The agent exceeded its configured limit. Simplify the request.",
        retryable = false, code = code,
    )
    // One code for a limit of one run and for a total over runs, so the sentence has to be true of both.
    "KAIT-E102" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "limit_exceeded",
        "The agent reached a configured limit. If it is a limit of one run, simplify the request. If it is a total over " +
            "several runs, the total is used up: a simpler request is refused too, until the total's next period.",
        retryable = false, code = code,
    )
    "KAIT-E123" -> HttpStatusCode.Conflict to errorResponse(
        "unknown_outcome",
        "The action may already have taken effect. Reconcile its intent identity before retrying.",
        retryable = false, code = code,
    )
    "KAIT-E124" -> HttpStatusCode.Conflict to errorResponse(
        "conversation_version_conflict",
        "Another writer saved this conversation first; this turn was not saved and was not re-run. Reload the conversation before deciding whether to apply it again.",
        retryable = false, code = code,
    )
    "KAIT-E126" -> HttpStatusCode.Conflict to errorResponse(
        "execution_conflict",
        "The stored run changed first and this change was not applied. Reload the run before deciding again; never repeat a step whose outcome you cannot see.",
        retryable = false, code = code,
    )
    "KAIT-E128" -> HttpStatusCode.Gone to errorResponse(
        "event_gap",
        ((error as? RunEventGapException)?.let { "Events of this run from sequence ${it.firstMissingSequence} are no longer kept. " }
            ?: "Events of this run are no longer kept. ") +
            "Nothing was skipped silently; read the run's outcome elsewhere instead of starting it again.",
        retryable = false, code = code,
    )
    "KAIT-E129" -> HttpStatusCode.Conflict to errorResponse(
        "run_conflict",
        "This run id was already started with a different request, and this request was not run. Repeat the original request to attach, or use a new run id.",
        retryable = false, code = code,
    )
    "KAIT-E130" -> HttpStatusCode.Conflict to errorResponse(
        "run_cancelled",
        "The run was cancelled before it finished; actions it started may already have taken effect. Check them before starting a new run.",
        retryable = false, code = code,
    )
    "KAIT-E131" -> HttpStatusCode.ServiceUnavailable to errorResponse(
        "run_capacity",
        "The server is starting no new runs now, at its limit or shutting down, and this run was not started. Retry later.",
        retryable = true, code = code,
    )
    "KAIT-E140" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "arguments_rejected",
        "This approval cannot take these arguments: its tool is not declared editable, or they do not match the " +
            "tool's schema. No decision was recorded.",
        retryable = false, code = code,
    )
    "KAIT-E139" -> HttpStatusCode.NotFound to errorResponse(
        "approval_not_found",
        "This turn waits for no approval with this id, and this decision changed nothing. Decide an approval the turn " +
            "lists; when it lists none, resume the turn.",
        retryable = false, code = code,
    )
    "KAIT-E111" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "budget_exceeded", "The agent exceeded its configured budget.",
        retryable = false, code = code,
    )
    "KAIT-E112" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "guardrail_tripwire", "The request was blocked by a guardrail.",
        retryable = false, code = code,
    )
    "KAIT-E114" -> HttpStatusCode.Forbidden to errorResponse(
        "tool_denied", "The requested action was not allowed for this caller.",
        retryable = false, code = code,
    )
    "KAIT-E117" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "model_refusal", "The model refused the request. Rephrase it.",
        retryable = false, code = code,
    )
    "KAIT-E121" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "answer_rejected",
        "The model's answer was rejected and no accepted answer was produced.",
        retryable = false, code = code,
    )
    "KAIT-E105" -> HttpStatusCode.BadGateway to errorResponse(
        "structured_output",
        "The model did not return valid structured output.",
        retryable = false, code = code,
    )
    "KAIT-E106" -> HttpStatusCode.InternalServerError to errorResponse(
        "checkpoint_failed",
        "The answer was produced but conversation history could not be saved.",
        retryable = false, code = code,
    )
    "KAIT-E104" -> HttpStatusCode.InternalServerError to errorResponse(
        "tool_error", "A tool failed while handling the request.",
        retryable = false, code = code,
    )
    else -> if (error.outcome == RunOutcome.ConfigurationError) {
        HttpStatusCode.InternalServerError to errorResponse(
            "configuration_error",
            "The agent is misconfigured. Check the server configuration.",
            retryable = false, code = code,
        )
    } else {
        HttpStatusCode.InternalServerError to errorResponse(
            "kait_error", "The agent run failed.", retryable = false, code = code,
        )
    }
}

internal fun internalError(): KaitErrorResponse = errorResponse(
    "internal_error",
    "Internal server error.",
    retryable = false,
)

internal fun errorResponse(
    type: String,
    message: String,
    retryable: Boolean,
    code: String? = null,
): KaitErrorResponse = KaitErrorResponse(KaitError(type, message, retryable, code))

internal val kaitJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

internal fun dev.ryvn.kait.FinishReason.wireName(): String = when (this) {
    dev.ryvn.kait.FinishReason.Stop -> "STOP"
    dev.ryvn.kait.FinishReason.ToolCalls -> "TOOL_CALLS"
    dev.ryvn.kait.FinishReason.Length -> "LENGTH"
    dev.ryvn.kait.FinishReason.ContentFilter -> "CONTENT_FILTER"
    dev.ryvn.kait.FinishReason.Unknown -> "UNKNOWN"
}
