@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.SimpleAgent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Registers `POST [path]` (JSON) and `POST [path]/stream` (SSE) for the installed agent inside your authenticate block; throws IllegalArgumentException at registration when the plugin, agent, or principal resolver is missing or [path] is invalid, and client disconnect cancels the run. */
public fun Route.kaitAgent(path: String = "/chat") {
    val runtime = kaitRuntime()
    val handler = requireNotNull(runtime.handler) {
        "kaitAgent(\"$path\") has no agent: set agent = createAgent { ... } or " +
            "agentWithContext(agent) { call -> ... } inside install(Kait) { ... }, " +
            "or pass an agent to kaitAgent(path, agent)."
    }
    registerKaitRoutes(path, runtime, handler)
}

/** Registers chat routes for [agent], using the installed principal resolver and SSE settings inside your authenticate block; throws IllegalArgumentException at registration when the plugin or principal resolver is missing or [path] is invalid, and client disconnect cancels the run. */
public fun Route.kaitAgent(path: String = "/chat", agent: SimpleAgent) {
    registerKaitRoutes(path, kaitRuntime(), agent.toHandler())
}

/** Registers chat routes for a typed-context [agent]; [context] is resolved per request, its exceptions become a 500 error response, registration throws IllegalArgumentException when the plugin or principal resolver is missing or [path] is invalid, and client disconnect cancels the run. */
public fun <C> Route.kaitAgent(
    path: String = "/chat",
    agent: Agent<C>,
    context: suspend (ApplicationCall) -> C,
) {
    registerKaitRoutes(path, kaitRuntime(), agent.toHandler(context))
}

private fun Route.kaitRuntime(): KaitRuntime =
    requireNotNull(application.attributes.getOrNull(KaitRuntimeKey)) {
        "kaitAgent requires install(Kait) { ... } before routing { kaitAgent(...) }: " +
            "install the Kait plugin first so the principal resolver and SSE settings are known."
    }

private fun Route.registerKaitRoutes(
    path: String,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    require(runtime.principalId != null || runtime.allowAnonymous) {
        "kaitAgent(\"$path\") requires an authenticated principal: set " +
            "principalId = { call -> call.principal<UserIdPrincipal>()?.name } inside " +
            "install(Kait) { ... } and wrap the route in authenticate { ... }, or set " +
            "allowAnonymous = true for a local single-user app. The client-supplied " +
            "conversationId is never used as identity."
    }
    val base = normalizePath(path)
    post(base.ifEmpty { "/" }) { handleInvoke(call, runtime, handler) }
    post("$base/stream") { handleStream(call, runtime, handler) }
}

private fun normalizePath(path: String): String {
    require(path.startsWith("/") && path.none { it.isWhitespace() || it == '?' || it == '#' }) {
        "kaitAgent path must start with '/' and contain no spaces, '?' or '#': " +
            "pass a path such as \"/chat\" instead of \"$path\"."
    }
    return path.trimEnd('/')
}

/** Namespaces a client [conversationId] (null or blank means default) under an authenticated [principalId], as the built-in routes do; throws IllegalArgumentException for a blank [principalId]. */
@ExperimentalKaitApi
public fun conversationIdFor(principalId: String, conversationId: String?): String {
    require(principalId.isNotBlank()) {
        "conversationIdFor principalId must not be blank: pass the " +
            "authenticated principal id, not an empty or missing identity."
    }
    val conversation = conversationId?.takeIf { it.isNotBlank() } ?: "default"
    return "kait:${principalId.length}:$principalId:$conversation"
}

private sealed interface Prepared {
    data class Ready(val request: ChatRequest, val conversationId: String?) : Prepared
    data class Rejected(val status: HttpStatusCode, val error: KaitErrorResponse) : Prepared
}

private suspend fun prepare(call: ApplicationCall, runtime: KaitRuntime): Prepared {
    val principalId = try {
        runtime.principalId?.invoke(call)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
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
        return rejected(HttpStatusCode.InternalServerError, internalError())
    }
    val body = try {
        call.receiveText()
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
        kaitJson.decodeFromString<ChatRequest>(body)
    } catch (e: SerializationException) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "Request body must be JSON such as " +
                    "{\"message\":\"...\",\"conversationId\":\"...\"}: ${e.message}",
                retryable = false,
            ),
        )
    } catch (e: IllegalArgumentException) {
        return rejected(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "Request body must be JSON such as " +
                    "{\"message\":\"...\",\"conversationId\":\"...\"}.",
                retryable = false,
            ),
        )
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
    return Prepared.Ready(
        request,
        suppliedConversation?.let { supplied ->
            if (anonymous) "kait:anon:$supplied"
            else conversationIdFor(principal, supplied)
        },
    )
}

private fun rejected(status: HttpStatusCode, error: KaitErrorResponse): Prepared.Rejected =
    Prepared.Rejected(status, error)

private suspend fun handleInvoke(
    call: ApplicationCall,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    when (val prepared = prepare(call, runtime)) {
        is Prepared.Rejected -> call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> {
            try {
                val result = handler.invoke(call, prepared.request.message, prepared.conversationId)
                call.respondText(
                    kaitJson.encodeToString(
                        ChatResponse(result.text, result.finishReason.wireName(), result.usage),
                    ),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val (status, error) = e.toHttpError()
                call.respondError(status, error)
            }
        }
    }
}

private suspend fun handleStream(
    call: ApplicationCall,
    runtime: KaitRuntime,
    handler: AgentHandler,
) {
    when (val prepared = prepare(call, runtime)) {
        is Prepared.Rejected -> call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> {
            val flow = try {
                handler.stream(call, prepared.request.message, prepared.conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val (status, error) = e.toHttpError()
                call.respondError(status, error)
                return
            }
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.response.header("X-Accel-Buffering", "no")
            call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                writeAgentSse(flow, runtime.heartbeatInterval, runtime.exposeToolPayloads) { chunk ->
                    writeStringUtf8(chunk)
                    flush()
                }
            }
        }
    }
}

/** Writes [flow] as SSE (`token`, `tool_started`, `tool_finished`, `custom`, `completed`, a terminal `error` event on flow failure, heartbeats when [heartbeatInterval] is positive, null disables them); [write] is called serially, write IOExceptions and cancellation propagate, and tool payloads stay hidden unless [exposeToolPayloads]. */
@ExperimentalKaitApi
public suspend fun writeAgentSse(
    flow: Flow<AgentEvent>,
    heartbeatInterval: Duration? = 15.seconds,
    exposeToolPayloads: Boolean = false,
    write: suspend (String) -> Unit,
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
        try {
            flow.collect { event -> writeLocked(event.toSse(exposeToolPayloads)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isWriteFailure(e)) throw e
            writeLocked(sseEvent("error", kaitJson.encodeToString(e.toHttpError().second)))
        } finally {
            heartbeat?.cancel()
        }
    }
}

private fun isWriteFailure(e: Exception): Boolean =
    e is java.io.IOException || e::class.simpleName == "ClosedWriteChannelException"

private fun AgentEvent.toSse(exposeToolPayloads: Boolean): String = when (this) {
    is AgentEvent.Token -> sseEvent("token", kaitJson.encodeToString(ChatTokenEvent(text, runId, eventId, sequence, schemaVersion)))
    is AgentEvent.ToolStarted -> sseEvent(
        "tool_started",
        kaitJson.encodeToString(
            ChatToolStartedEvent(id, name, arguments.takeIf { exposeToolPayloads }, runId, eventId, sequence, schemaVersion),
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
                put("payload", payload)
                put("runId", runId)
                put("eventId", eventId)
                put("sequence", sequence)
                put("schemaVersion", schemaVersion)
            },
        ),
    )
    is AgentEvent.Completed -> sseEvent(
        "completed",
        kaitJson.encodeToString(ChatResponse(text, finishReason.wireName(), usage, runId, eventId, sequence, schemaVersion)),
    )
}

private fun sseEvent(name: String, data: String): String = "event: $name\ndata: $data\n\n"

private suspend fun ApplicationCall.respondError(
    status: HttpStatusCode,
    error: KaitErrorResponse,
) {
    respondText(kaitJson.encodeToString(error), ContentType.Application.Json, status)
}

/** Maps a run failure to the HTTP status and structured error body the built-in routes return, keyed by the exception's KAIT code; unknown failures become a generic 500 without internal detail. Never throws; rethrow CancellationException before calling, as it would map to a generic 500. */
@ExperimentalKaitApi
public fun kaitHttpError(error: Throwable): Pair<HttpStatusCode, KaitErrorResponse> {
    if (error is KaitException) return kaitErrorByCode(error.code, error)
    return HttpStatusCode.InternalServerError to internalError()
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
        retryable = (error as? ProviderException)?.statusCode
            .let { it == null || it == 429 || it >= 500 },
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
    "KAIT-E101", "KAIT-E102" -> HttpStatusCode.UnprocessableEntity to errorResponse(
        "limit_exceeded", "The agent exceeded its configured limit. Simplify the request.",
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
        "The model did not return valid structured output. Retry.",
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

private fun internalError(): KaitErrorResponse = errorResponse(
    "internal_error",
    "Internal server error.",
    retryable = false,
)

private fun errorResponse(
    type: String,
    message: String,
    retryable: Boolean,
    code: String? = null,
): KaitErrorResponse = KaitErrorResponse(KaitError(type, message, retryable, code))

internal val kaitJson: Json = Json {
    encodeDefaults = true
}

private fun dev.ryvn.kait.FinishReason.wireName(): String = when (this) {
    dev.ryvn.kait.FinishReason.Stop -> "STOP"
    dev.ryvn.kait.FinishReason.ToolCalls -> "TOOL_CALLS"
    dev.ryvn.kait.FinishReason.Length -> "LENGTH"
    dev.ryvn.kait.FinishReason.ContentFilter -> "CONTENT_FILTER"
    dev.ryvn.kait.FinishReason.Unknown -> "UNKNOWN"
}
