@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The tenant of every owner the turn routes build: they key a turn by the principal alone, as conversations and runs. */
private const val TURN_ROUTES_TENANT = "kait-ktor"

/**
 * Experimental: registers the routes of turns that can pause for a person, inside your authenticate block:
 * - `POST [path]/{runId}` starts turn `runId` with a chat request body (`{"message":"...","conversationId":"..."}`) and
 *   answers the turn as JSON; `POST [path]/{runId}/stream` answers it as SSE, the run's events then one `turn` event.
 * - `GET [path]/{runId}/approvals` lists the approvals the paused turn still waits for, each with its call's arguments.
 * - `POST [path]/{runId}/decisions` records one decision without running anything: `{"approvalId":"...",
 *   "decision":"approve"}` or `{"approvalId":"...","decision":"reject","message":"..."}`.
 * - `POST [path]/{runId}/resume` continues the turn and answers it as JSON; `POST [path]/{runId}/resume/stream` as SSE.
 *
 * The turn's owner ([turnOwnerFor]) and the decider of every decision are the principal the plugin's `principalId`
 * resolves for the request, never a field of its body; a request without one is 401, also when `allowAnonymous` is
 * set. Run ids are namespaced under the principal as [runIdFor] does, and the agent checks the owner again, so
 * another principal's turn answers 404 exactly as one that does not exist. Only the owner reaches a turn through
 * these routes, so the arguments of its pending approvals go to the owner only, and the owner is the decider: the
 * tool's approver rule decides whether the owner may decide (a refused decider is 403). Failures map as
 * docs/ktor-errors.md lists. [context] is resolved per start and resume request. Registration throws
 * IllegalArgumentException when the plugin or its principal resolver is missing or [path] is invalid.
 */
@ExperimentalKaitApi
public fun <C> Route.kaitTurns(
    agent: Agent<C>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/turns",
) {
    val runtime = kaitRuntime("kaitTurns")
    require(runtime.principalId != null) {
        "kaitTurns(\"$path\") requires an authenticated principal, also when allowAnonymous is set, because a " +
            "turn's owner and every decider come from it: set principalId = { call -> " +
            "call.principal<UserIdPrincipal>()?.name } inside install(Kait) { ... } and wrap the routes in " +
            "authenticate { ... }."
    }
    val base = normalizePath(path, "kaitTurns", "/turns")
    val turns = TurnRoutes(agent, context, runtime)
    post("$base/{runId}") { turns.start(call, stream = false) }
    post("$base/{runId}/stream") { turns.start(call, stream = true) }
    get("$base/{runId}/approvals") { turns.approvals(call) }
    post("$base/{runId}/decisions") { turns.decide(call) }
    post("$base/{runId}/resume") { turns.resume(call, stream = false) }
    post("$base/{runId}/resume/stream") { turns.resume(call, stream = true) }
}

/**
 * Experimental: the owner the turn routes start and resume turns of the authenticated [principalId] for, for your own
 * route over the same turns, with [runIdFor] for the run id; throws IllegalArgumentException for a blank [principalId].
 */
@ExperimentalKaitApi
public fun turnOwnerFor(principalId: String): TurnOwner {
    require(principalId.isNotBlank()) {
        "turnOwnerFor principalId must not be blank: pass the authenticated principal id, not an empty or missing identity."
    }
    return TurnOwner(principalId, TURN_ROUTES_TENANT)
}

/** Who a turn request is for: the client's [clientRunId], the store's [runId] under the principal, and the owner. */
private class TurnCaller(val clientRunId: String, val runId: String, val owner: TurnOwner, val caller: Caller)

private class TurnRoutes<C>(
    private val agent: Agent<C>,
    private val context: suspend (ApplicationCall) -> C,
    private val runtime: KaitRuntime,
) {
    suspend fun start(call: ApplicationCall, stream: Boolean) {
        val turn = turnCaller(call) ?: return
        val request = when (val prepared = prepareChat(call, turn.caller)) {
            is Rejected -> return call.respondError(prepared.status, prepared.error)
            is Prepared.Ready -> prepared
        }
        val turnContext = contextOf(call) ?: return
        if (stream) {
            val flow = agent.streamTurn(request.request.message, request.conversationId, turnContext, turn.runId, turn.owner)
            call.respondTurnSse(turn.clientRunId, flow)
        } else {
            respondTurn(call, turn.clientRunId) {
                agent.start(request.request.message, request.conversationId, turnContext, turn.runId, turn.owner)
            }
        }
    }

    suspend fun approvals(call: ApplicationCall) {
        val turn = turnCaller(call) ?: return
        val pending = try {
            agent.pendingApprovals(turn.runId, turn.owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false)
            return call.respondError(status, error)
        }
        call.respondApprovals(turn.clientRunId, pending)
    }

    suspend fun decide(call: ApplicationCall) {
        val turn = turnCaller(call) ?: return
        val decision = readDecision(call, turn.caller.principal) ?: return
        val pending = try {
            agent.decide(turn.runId, turn.owner, decision)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false)
            return call.respondError(status, error)
        }
        call.respondApprovals(turn.clientRunId, pending)
    }

    suspend fun resume(call: ApplicationCall, stream: Boolean) {
        val turn = turnCaller(call) ?: return
        val turnContext = contextOf(call) ?: return
        if (stream) {
            call.respondTurnSse(turn.clientRunId, agent.streamResume(turn.runId, turnContext, turn.owner))
        } else {
            respondTurn(call, turn.clientRunId) { agent.resume(turn.runId, turnContext, turn.owner) }
        }
    }

    /** The request's principal and run, or null after answering 401 without a principal or 400 for an invalid run id. */
    private suspend fun turnCaller(call: ApplicationCall): TurnCaller? {
        val caller = when (val identified = identify(call, runtime)) {
            is Rejected -> {
                call.respondError(identified.status, identified.error)
                return null
            }
            is Caller -> identified
        }
        if (caller.anonymous) {
            call.respondError(
                HttpStatusCode.Unauthorized,
                errorResponse("unauthorized", "Authentication is required.", retryable = false),
            )
            return null
        }
        val runId = call.parameters["runId"]
        if (!isValidRunId(runId)) {
            call.respondError(HttpStatusCode.BadRequest, invalidRunId())
            return null
        }
        return TurnCaller(runId, runIdFor(caller.principal, runId), turnOwnerFor(caller.principal), caller)
    }

    private suspend fun contextOf(call: ApplicationCall): C? = try {
        context(call)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        call.respondError(HttpStatusCode.InternalServerError, internalError())
        null
    }

    private suspend fun respondTurn(call: ApplicationCall, clientRunId: String, run: suspend () -> Turn) {
        val writes = WritesInRequest()
        val turn = try {
            withContext(writes.recorder) { run() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = writes.called)
            return call.respondError(status, error)
        }
        call.respondText(turnJson(clientRunId, turn).toString(), ContentType.Application.Json, HttpStatusCode.OK)
    }

    private suspend fun ApplicationCall.respondTurnSse(clientRunId: String, flow: Flow<TurnEvent>) {
        response.header(HttpHeaders.CacheControl, "no-cache")
        response.header("X-Accel-Buffering", "no")
        respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            writeSseOf(
                flow,
                runtime.heartbeatInterval,
                { error, afterWrite -> turnHttpError(error, afterWrite).second },
                { item ->
                    when (item) {
                        is TurnEvent.Progress -> item.event.toSse(runtime.exposeToolPayloads, eventIds = false)
                        is Turn -> sseEvent("turn", turnJson(clientRunId, item).toString())
                    }
                },
            ) { chunk ->
                writeStringUtf8(chunk)
                flush()
            }
        }
    }
}

private suspend fun ApplicationCall.respondApprovals(clientRunId: String, approvals: List<PendingApproval>) {
    respondText(
        buildJsonObject {
            put("runId", clientRunId)
            put("approvals", approvalsJson(approvals))
        }.toString(),
        ContentType.Application.Json,
        HttpStatusCode.OK,
    )
}

private fun turnJson(clientRunId: String, turn: Turn): JsonObject = when (turn) {
    is Turn.Completed -> buildJsonObject {
        put("runId", clientRunId)
        put("status", "completed")
        put("text", turn.result.text)
        put("finishReason", turn.result.finishReason.wireName())
        turn.result.usage.recordedOrNull()?.let { put("usage", kaitJson.encodeToJsonElement(Usage.serializer(), it)) }
    }
    is Turn.AwaitingApproval -> buildJsonObject {
        put("runId", clientRunId)
        put("status", "awaiting_approval")
        put("approvals", approvalsJson(turn.approvals))
    }
}

private fun approvalsJson(approvals: List<PendingApproval>): JsonArray = buildJsonArray {
    for (approval in approvals) {
        add(
            buildJsonObject {
                put("approvalId", approval.approvalId)
                put("toolCallId", approval.toolCallId)
                put("toolName", approval.toolName)
                put("arguments", approval.arguments)
                put("expiresAt", approval.expiresAt.toString())
            },
        )
    }
}

private const val decisionExample =
    "{\"approvalId\":\"...\",\"decision\":\"approve\"} or {\"approvalId\":\"...\",\"decision\":\"reject\",\"message\":\"...\"}"

/** The decision of [call]'s body by [decider], or null after answering 400; fields other than these are ignored. */
private suspend fun readDecision(call: ApplicationCall, decider: String): ApprovalDecision? {
    suspend fun bad(problem: String): ApprovalDecision? {
        call.respondError(HttpStatusCode.BadRequest, errorResponse("bad_request", "$problem Send JSON such as $decisionExample.", retryable = false))
        return null
    }
    val body = try {
        call.receiveText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return bad("Request body could not be read.")
    }
    val root = try {
        kaitJson.parseToJsonElement(body)
    } catch (e: SerializationException) {
        return bad("Request body must be JSON.")
    }
    if (root !is JsonObject) return bad("Request body must be a JSON object.")
    fun text(key: String): String? = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val approvalId = text("approvalId")
    if (approvalId.isNullOrBlank() || approvalId.length > 128 || approvalId.any { it.isISOControl() }) {
        return bad("Field \"approvalId\" must be the id of an approval the turn lists.")
    }
    return when (text("decision")) {
        "approve" -> ApprovalDecision.approve(approvalId, by = decider)
        "reject" -> {
            val message = text("message")
            if (message.isNullOrBlank()) return bad("Field \"message\" must say why, for a rejection.")
            ApprovalDecision.reject(approvalId, by = decider, message = message)
        }
        else -> bad("Field \"decision\" must be \"approve\" or \"reject\".")
    }
}

/** One reason's answer on the turn routes; see docs/ktor-errors.md, "Turn routes". */
private class TurnConflict(val status: HttpStatusCode, val type: String, val message: String, val retryable: Boolean)

private fun turnConflict(reason: ExecutionConflictReason): TurnConflict? = when (reason) {
    ExecutionConflictReason.RunNotFound -> TurnConflict(
        HttpStatusCode.NotFound, "not_found",
        "No turn with this id is visible to you. Start it with POST first.", retryable = false,
    )
    ExecutionConflictReason.ApproverRefused -> TurnConflict(
        HttpStatusCode.Forbidden, "approver_refused",
        "You may not decide this approval, and no decision was recorded.", retryable = false,
    )
    ExecutionConflictReason.RunFinished -> TurnConflict(
        HttpStatusCode.Conflict, "run_finished",
        "This turn has finished and was not run again. Start a new turn with a new run id.", retryable = false,
    )
    ExecutionConflictReason.ApprovalExpired -> TurnConflict(
        HttpStatusCode.Conflict, "approval_expired",
        "This approval expired and was not used. Resume the turn to tell the model, or start a new turn.", retryable = false,
    )
    ExecutionConflictReason.ApprovalDecided -> TurnConflict(
        HttpStatusCode.Conflict, "approval_decided",
        "This approval was already decided otherwise, and this decision was not recorded.", retryable = false,
    )
    ExecutionConflictReason.StepRunning -> TurnConflict(
        HttpStatusCode.Conflict, "step_running",
        "A write of this turn is still running in another request. Retry later; it never runs twice.", retryable = true,
    )
    ExecutionConflictReason.StepOutcomeUnknown -> TurnConflict(
        HttpStatusCode.Conflict, "unknown_outcome",
        "A write of this turn may already have taken effect. Reconcile it by its idempotency key before acting again.",
        retryable = false,
    )
    else -> null
}

/**
 * The turn routes' answer to [error]: [kaitHttpError] with an [ExecutionConflictException] mapped by its reason. Never
 * retryable after a write ran in the request ([afterWrite]).
 */
internal fun turnHttpError(error: Throwable, afterWrite: Boolean): Pair<HttpStatusCode, KaitErrorResponse> {
    val conflict = (error as? ExecutionConflictException)?.let { turnConflict(it.reason) }
        ?: return kaitHttpError(error, afterWrite)
    val repeatable = conflict.retryable && !afterWrite
    val message = if (conflict.retryable && afterWrite) {
        "${conflict.message} A write tool already ran in this request, so repeating it could repeat that write."
    } else {
        conflict.message
    }
    return conflict.status to errorResponse(conflict.type, message, retryable = repeatable, code = (error as ExecutionConflictException).code)
}
