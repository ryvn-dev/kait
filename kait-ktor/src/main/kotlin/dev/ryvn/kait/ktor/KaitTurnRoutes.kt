@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.approvalByReference
import dev.ryvn.kait.decide
import dev.ryvn.kait.decideAsApprover
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.pendingApprovalsFor
import dev.ryvn.kait.requestStop
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.streamResume
import dev.ryvn.kait.streamTurn
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Experimental: registers the routes of turns that can pause for a person, inside your authenticate block. For the
 * turn's owner:
 * - `POST [path]/{runId}` starts turn `runId` with a chat request body (`{"message":"...","conversationId":"..."}`) and
 *   answers the turn as JSON; `POST [path]/{runId}/stream` answers it as SSE, the run's events then one `turn` event.
 * - `GET [path]/{runId}/approvals` lists the approvals the paused turn still waits for. The owner's answers carry each
 *   call's arguments only when the plugin's `exposeToolPayloads` is set, null otherwise.
 * - `POST [path]/{runId}/decisions` records one decision without running anything: `{"approvalId":"...",
 *   "decision":"approve"}`, with `"arguments":{...}` to approve the call with changed arguments when its tool is
 *   declared editable, or `{"approvalId":"...","decision":"reject","message":"..."}`. Either may carry `"note":"..."`,
 *   kept with the approval ([ApprovalDecision.note]) and answered by no route.
 * - `POST [path]/{runId}/resume` continues the turn and answers it as JSON; `POST [path]/{runId}/resume/stream` as SSE.
 * - `POST [path]/{runId}/stop` asks the turn to stop, also while another request or process runs it: `{}` finishes it where it
 *   stops, `{"resumable":true}` lets a later resume go on from there, and `"reason":"..."` is kept with the request and answered
 *   by no route. The answer's `status` is `stop_requested`, or `stopped` once the turn came to the request; the request that runs
 *   the turn answers `stopped` too.
 *
 * For an approver, any authenticated principal, addressed by the `approvalRef` each pending approval carries, which
 * the application hands to the person who should decide. It is the reference the execution store issued for the
 * approval ([PendingApproval.reference]), a random token that reveals nothing about the approval, its run or its owner;
 * with a store that issues none it is null, and the approver routes answer 404:
 * - `GET [approvalsPath]/{approvalRef}` lists the turn's pending approvals the tool's approver rule accepts the
 *   principal for, always with what deciding needs: their arguments, `requestedBy`, the principal the turn belongs to
 *   (null for a run id [turnRunIdFor] or [runIdFor] did not make), and `domainVersion`.
 * - `POST [approvalsPath]/{approvalRef}/decisions` records one decision, with the same body as the owner's, for the
 *   approval the reference names only: a body that names another is 400 and records nothing.
 *
 * The owner ([turnOwnerFor], with the tenant of the plugin's `tenantOf`), the decider of every decision and who asks for a
 * stop are the principal the plugin's `principalId` resolves for the request, never a field of its body; a request without one is
 * 401, also when `allowAnonymous` is set. Owner run ids and conversation ids are namespaced under the principal and,
 * with the plugin's `tenantOf`, under the tenant ([runIdFor] and [conversationIdFor] with a tenant), and the agent
 * checks the owner again, so another principal's turn answers 404 exactly as one that
 * does not exist. On the approver routes the approver rule decides who may see and decide: a principal it refuses gets
 * the same 404 as for a missing run or a reference that names none, and never sees arguments. Cross-tenant approval is
 * not supported: a decider whose `tenantOf` tenant differs from the turn's gets that 404 before the rule is asked. Whether
 * the owner may decide is the rule's answer too (a refused owner is 403 on the owner's route). Failures map as
 * docs/ktor-errors.md lists.
 * [context] is resolved per start and resume request. Registration throws KaitConfigurationException (KAIT-E226) when the plugin or
 * its principal resolver is missing, or [path] or [approvalsPath] is invalid or the two are the same.
 */
@ExperimentalKaitApi
public fun <C> Route.kaitTurns(
    agent: Agent<C>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/turns",
    approvalsPath: String = "/approvals",
) {
    val runtime = kaitRuntime("kaitTurns")
    requireRegistration(runtime.principalId != null) {
        "kaitTurns(\"$path\") requires an authenticated principal, also when allowAnonymous is set, because a " +
            "turn's owner and every decider come from it: set principalId = { call -> " +
            "call.principal<UserIdPrincipal>()?.name } inside install(Kait) { ... } and wrap the routes in " +
            "authenticate { ... }."
    }
    val base = normalizePath(path, "kaitTurns", "/turns")
    val approvalsBase = normalizePath(approvalsPath, "kaitTurns", "/approvals")
    requireRegistration(base != approvalsBase) {
        "kaitTurns path and approvalsPath must differ, so a run id never reads as an approval reference: pass " +
            "path = \"/turns\" and approvalsPath = \"/approvals\"."
    }
    val turns = TurnRoutes(agent, context, runtime)
    post("$base/{runId}") { if (requireJsonBody(call)) turns.start(call, stream = false) }
    post("$base/{runId}/stream") { if (requireJsonBody(call)) turns.start(call, stream = true) }
    get("$base/{runId}/approvals") { turns.approvals(call) }
    post("$base/{runId}/decisions") { if (requireJsonBody(call)) turns.decide(call) }
    post("$base/{runId}/resume") { if (requireJsonBody(call)) turns.resume(call, stream = false) }
    post("$base/{runId}/resume/stream") { if (requireJsonBody(call)) turns.resume(call, stream = true) }
    post("$base/{runId}/stop") { if (requireJsonBody(call)) turns.stop(call) }
    get("$approvalsBase/{approvalRef}") { turns.approverList(call) }
    post("$approvalsBase/{approvalRef}/decisions") { if (requireJsonBody(call)) turns.approverDecide(call) }
}

/**
 * Experimental: the owner the turn routes start and resume turns of the authenticated [principalId] in [tenant] for,
 * for your own route over the same turns, with [turnRunIdFor] for the run id. [tenant] is what the plugin's `tenantOf`
 * resolves, `kait-ktor` without it. Throws IllegalArgumentException for a blank argument.
 */
@ExperimentalKaitApi
public fun turnOwnerFor(principalId: String, tenant: String = ScopedIds.NO_TENANT_OWNER): TurnOwner {
    require(principalId.isNotBlank()) {
        "turnOwnerFor principalId must not be blank: pass the authenticated principal id, not an empty or missing identity."
    }
    require(tenant.isNotBlank()) { "turnOwnerFor tenant must not be blank: pass the tenant tenantOf resolves." }
    return TurnOwner(principalId, tenant)
}

/**
 * Experimental: the execution store's run id the turn routes use for [runId] of [principalId] in [tenant]: for the
 * default `kait-ktor`, the routes' tenant without the plugin's `tenantOf`, the same as [runIdFor], otherwise also
 * namespaced under the tenant, so the same principal id in two tenants never shares a turn. With `tenantOf` set the
 * routes prefix every tenant, one named `kait-ktor` too; use [runIdFor] with a tenant then. Throws
 * IllegalArgumentException for a blank argument.
 */
@ExperimentalKaitApi
public fun turnRunIdFor(principalId: String, runId: String, tenant: String = ScopedIds.NO_TENANT_OWNER): String {
    requireTenant("turnRunIdFor", tenant)
    return ScopedIds.inTenant(tenant.takeUnless { it == ScopedIds.NO_TENANT_OWNER }, runIdFor(principalId, runId))
}

/** Who a turn request is for: the client's [clientRunId], the store's [runId] under the owner, and the owner. */
private class TurnCaller(val clientRunId: String, val runId: String, val owner: TurnOwner, val caller: Caller)

/** True when [ref] has the shape of a store-issued reference: base64url characters, of a bounded length. */
private fun referenceShaped(ref: String?): Boolean =
    ref != null && ref.length in 16..256 && ref.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

private class TurnRoutes<C>(
    private val agent: Agent<C>,
    private val context: suspend (ApplicationCall) -> C,
    private val runtime: KaitRuntime,
) {
    suspend fun start(call: ApplicationCall, stream: Boolean) {
        val turn = turnCaller(call) ?: return
        val request = when (val prepared = prepareChat(call, turn.caller, runtime)) {
            is Rejected -> return call.respondError(prepared.status, prepared.error)
            is Prepared.Ready -> prepared
        }
        val turnContext = contextOf(call) ?: return
        if (stream) {
            val flow = agent.streamTurn(request.request.message, turnContext, turn.runId, request.conversationId, turn.owner)
            call.respondTurnSse(turn.clientRunId, turn.runId, flow, onStart = true)
        } else {
            respondTurn(call, turn.clientRunId, turn.runId, onStart = true) {
                agent.start(request.request.message, turnContext, turn.runId, request.conversationId, turn.owner)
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
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        call.respondApprovals(turn.clientRunId, pending, runtime.exposeToolPayloads)
    }

    suspend fun approverList(call: ApplicationCall) {
        val caller = callerOf(call) ?: return
        val approver = caller.principal
        val (runId, approvalId) = approvalOf(call, caller.tenant) ?: return
        val pending = try {
            agent.pendingApprovalsFor(runId, approvalId, approver)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = approverHttpError(e)
            return call.respondFailure(e, status, error, runId)
        }
        call.respondApproverApprovals(runId, pending)
    }

    suspend fun approverDecide(call: ApplicationCall) {
        val caller = callerOf(call) ?: return
        val approver = caller.principal
        val (runId, approvalId) = approvalOf(call, caller.tenant) ?: return
        val decision = readDecision(call, approver, runtime.maxRequestBytes) ?: return
        if (decision.approvalId != approvalId) {
            return call.respondError(
                HttpStatusCode.BadRequest,
                errorResponse(
                    "bad_request",
                    "Field \"approvalId\" must be the approval this reference names, and nothing was recorded. Decide " +
                        "another approval through its own approvalRef.",
                    retryable = false,
                ),
            )
        }
        val pending = try {
            agent.decideAsApprover(runId, decision)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = approverHttpError(e)
            return call.respondFailure(e, status, error, runId)
        }
        call.respondApproverApprovals(runId, pending)
    }

    suspend fun decide(call: ApplicationCall) {
        val turn = turnCaller(call) ?: return
        val decision = readDecision(call, turn.caller.principal, runtime.maxRequestBytes) ?: return
        val pending = try {
            agent.decide(turn.runId, turn.owner, decision)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false)
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        call.respondApprovals(turn.clientRunId, pending, runtime.exposeToolPayloads)
    }

    suspend fun resume(call: ApplicationCall, stream: Boolean) {
        val turn = turnCaller(call) ?: return
        val turnContext = contextOf(call) ?: return
        if (stream) {
            call.respondTurnSse(turn.clientRunId, turn.runId, agent.streamResume(turn.runId, turnContext, turn.owner))
        } else {
            respondTurn(call, turn.clientRunId, turn.runId) { agent.resume(turn.runId, turnContext, turn.owner) }
        }
    }

    suspend fun stop(call: ApplicationCall) {
        val turn = turnCaller(call) ?: return
        val asked = readStop(call, runtime.maxRequestBytes) ?: return
        val request = try {
            agent.requestStop(turn.runId, turn.owner, by = turn.caller.principal, reason = asked.reason, resumable = asked.resumable)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false, runId = turn.runId)
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        call.respondJson(stopJson(turn.clientRunId, if (request.seen) "stopped" else "stop_requested", request))
    }

    /** The request's authenticated principal, or null after answering 401 without one (anonymous included) or 500. */
    private suspend fun callerOf(call: ApplicationCall): Caller? {
        val caller = when (val identified = identify(call, runtime)) {
            is Rejected -> {
                call.respondError(identified.status, identified.error)
                return null
            }
            is Caller -> identified
        }
        if (caller.anonymous) {
            call.respondError(HttpStatusCode.Unauthorized, unauthorized())
            return null
        }
        return caller
    }

    /**
     * The run id and approval id the request's `approvalRef` names, resolved by the agent's execution store; null after
     * answering 404 for a reference the store did not issue and for one whose run belongs to another [tenant], alike,
     * before the approver rule is asked, or after answering the store's failure. A null [tenant], without the plugin's
     * `tenantOf`, owns only runs scoped under no tenant.
     */
    private suspend fun approvalOf(call: ApplicationCall, tenant: String?): Pair<String, String>? {
        val reference = call.parameters["approvalRef"]
        if (!referenceShaped(reference)) {
            call.respondNotFound()
            return null
        }
        val approval = try {
            agent.approvalByReference(reference!!)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = approverHttpError(e)
            call.respondFailure(e, status, error)
            return null
        }
        if (approval == null || !ScopedIds.inTenantOf(approval.binding.runId, tenant)) {
            call.respondNotFound()
            return null
        }
        return approval.binding.runId to approval.approvalId
    }

    /** The request's owner and run, or null after answering 401 without a principal or tenant, 400 for an invalid run id. */
    private suspend fun turnCaller(call: ApplicationCall): TurnCaller? {
        val caller = callerOf(call) ?: return null
        val runId = call.parameters["runId"]
        if (!isValidRunId(runId)) {
            call.respondError(HttpStatusCode.BadRequest, invalidRunId())
            return null
        }
        return TurnCaller(
            runId, caller.scoped(runId), turnOwnerFor(caller.principal, caller.tenant ?: ScopedIds.NO_TENANT_OWNER), caller,
        )
    }

    private suspend fun contextOf(call: ApplicationCall): C? = try {
        context(call)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        call.respondFailure(e, HttpStatusCode.InternalServerError, internalError())
        null
    }

    private suspend fun respondTurn(
        call: ApplicationCall,
        clientRunId: String,
        runId: String,
        onStart: Boolean = false,
        run: suspend () -> Turn,
    ) {
        val writes = WritesInRequest()
        val turn = try {
            withContext(writes.recorder) { run() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = writes.called, onStart = onStart, runId = runId)
            return call.respondFailure(e, status, error, runId, clientRunId)
        }
        call.respondText(
            turnJson(clientRunId, turn, runtime.exposeToolPayloads).toString(), ContentType.Application.Json, HttpStatusCode.OK,
        )
    }

    private suspend fun ApplicationCall.respondTurnSse(
        clientRunId: String,
        runId: String,
        flow: Flow<TurnEvent>,
        onStart: Boolean = false,
    ) {
        response.header(HttpHeaders.CacheControl, "no-cache")
        response.header("X-Accel-Buffering", "no")
        respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            writeSseOf(
                flow,
                runtime.heartbeatInterval,
                { error, afterWrite -> turnHttpError(error, afterWrite, onStart, runId) },
                { null },
                { item ->
                    when (item) {
                        is TurnEvent.Progress -> item.event.toSse(runtime.exposeToolPayloads, eventIds = false)
                        is Turn -> sseEvent("turn", turnJson(clientRunId, item, runtime.exposeToolPayloads).toString())
                    }
                },
                { chunk ->
                    writeStringUtf8(chunk)
                    flush()
                },
                runId,
                errorRunId = clientRunId,
            )
        }
    }
}

private fun unauthorized(): KaitErrorResponse = errorResponse("unauthorized", "Authentication is required.", retryable = false)

/** The not-found answer of the turn routes, the same for a missing turn, another's turn and a refused approver. */
private suspend fun ApplicationCall.respondNotFound() {
    val (status, error) = turnHttpError(ExecutionConflictException("", ExecutionConflictReason.RunNotFound), afterWrite = false)
    respondError(status, error)
}

/** [turnHttpError] for the approver routes, where a refused decider is answered as a turn that does not exist. */
private fun approverHttpError(error: Throwable): Pair<HttpStatusCode, KaitErrorResponse> =
    if (error is ExecutionConflictException && error.reason == ExecutionConflictReason.ApproverRefused) {
        turnHttpError(ExecutionConflictException(error.runId, ExecutionConflictReason.RunNotFound), afterWrite = false)
    } else {
        turnHttpError(error, afterWrite = false)
    }

/** A turn's approvals for its owner, with [arguments] as the plugin's `exposeToolPayloads` says. */
private suspend fun ApplicationCall.respondApprovals(
    clientRunId: String,
    approvals: List<PendingApproval>,
    arguments: Boolean,
) = respondJson(
    buildJsonObject {
        put("runId", clientRunId)
        put("approvals", approvalsJson(approvals, arguments))
    },
)

/**
 * The approvals of run [runId] for an approver its tools' rules accepted: no run id, always the arguments, and who
 * asked for the call and the version it is about, which no other route answers.
 */
private suspend fun ApplicationCall.respondApproverApprovals(runId: String, approvals: List<PendingApproval>) = respondJson(
    buildJsonObject {
        put(
            "approvals",
            buildJsonArray {
                for (approval in approvals) {
                    val extra = buildJsonObject {
                        put("requestedBy", ScopedIds.principalOf(runId))
                        put("domainVersion", approval.binding.domainVersion)
                    }
                    add(JsonObject(approvalJson(approval, arguments = true) + extra))
                }
            },
        )
    },
)

private suspend fun ApplicationCall.respondJson(body: JsonObject) =
    respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.OK)

private fun turnJson(clientRunId: String, turn: Turn, arguments: Boolean): JsonObject = when (turn) {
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
        put("approvals", approvalsJson(turn.approvals, arguments))
    }
    is Turn.Stopped -> stopJson(clientRunId, "stopped", turn.request)
}

private fun stopJson(clientRunId: String, status: String, request: StopRequest): JsonObject = buildJsonObject {
    put("runId", clientRunId)
    put("status", status)
    put("resumable", request.resumable)
}

/**
 * [approvals] as the turn routes answer them, with each call's arguments and the reason built from them when [arguments],
 * otherwise null.
 */
private fun approvalsJson(approvals: List<PendingApproval>, arguments: Boolean): JsonArray =
    JsonArray(approvals.map { approvalJson(it, arguments) })

private fun approvalJson(approval: PendingApproval, arguments: Boolean): JsonObject = buildJsonObject {
    put("approvalId", approval.approvalId)
    put("toolCallId", approval.toolCallId)
    put("toolName", approval.toolName)
    put("arguments", if (arguments) approval.arguments else JsonNull)
    put("because", approval.because.takeIf { arguments })
    put("expiresAt", approval.expiresAt.toString())
    put("approvalRef", approval.reference)
}

private const val decisionExample =
    "{\"approvalId\":\"...\",\"decision\":\"approve\"} or {\"approvalId\":\"...\",\"decision\":\"reject\",\"message\":\"...\"}"

/** The JSON object [call]'s body holds, null after [bad] answered 400, or after answering 413 for a body over [maxBytes]. */
private suspend fun readObject(
    call: ApplicationCall,
    maxBytes: Long,
    bad: suspend (problem: String) -> Unit,
): JsonObject? {
    val body = try {
        receiveBoundedText(call, maxBytes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        bad("Request body could not be read.")
        return null
    }
    if (body == null) {
        call.respondError(HttpStatusCode.PayloadTooLarge, bodyTooLarge(maxBytes))
        return null
    }
    val root = try {
        kaitJson.parseToJsonElement(body)
    } catch (e: SerializationException) {
        bad("Request body must be JSON.")
        return null
    }
    if (root !is JsonObject) bad("Request body must be a JSON object.")
    return root as? JsonObject
}

/** What a stop request asks for. */
private class StopAsked(val reason: String?, val resumable: Boolean)

/**
 * The stop [call]'s body asks for, or null after answering 400, or 413 for a body over [maxBytes]. A field it does not know is
 * refused: a misspelt `resumable` would finish a turn that was meant to go on.
 */
private suspend fun readStop(call: ApplicationCall, maxBytes: Long): StopAsked? {
    suspend fun bad(problem: String): StopAsked? {
        val example = "Send JSON such as {} or {\"resumable\":true,\"reason\":\"...\"}; nothing was asked to stop."
        call.respondError(HttpStatusCode.BadRequest, errorResponse("bad_request", "$problem $example", retryable = false))
        return null
    }
    val root = readObject(call, maxBytes) { bad(it) } ?: return null
    (root.keys - setOf("reason", "resumable")).firstOrNull()?.let {
        return bad("A stop request has the fields \"reason\" and \"resumable\" and no other.")
    }
    val resumable = root["resumable"]?.let { field ->
        (field as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return bad("Field \"resumable\" must be true or false.")
    }
    val reason = root["reason"]?.takeUnless { it is JsonNull }?.let { field ->
        (field as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { oneLine(it, StopRequest.MAX_REASON_LENGTH) }
            ?: return bad("Field \"reason\" must be text of 1 to ${StopRequest.MAX_REASON_LENGTH} characters on one line, with no control characters.")
    }
    return StopAsked(reason, resumable == true)
}

private fun oneLine(text: String, max: Int): Boolean = text.isNotBlank() && text.length <= max && text.none { it.isISOControl() }

/**
 * The decision of [call]'s body by [decider], or null after answering 400, or 413 for a body over [maxBytes]; fields
 * other than these are ignored.
 */
private suspend fun readDecision(call: ApplicationCall, decider: String, maxBytes: Long): ApprovalDecision? {
    suspend fun bad(problem: String): ApprovalDecision? {
        call.respondError(HttpStatusCode.BadRequest, errorResponse("bad_request", "$problem Send JSON such as $decisionExample.", retryable = false))
        return null
    }
    val root = readObject(call, maxBytes) { bad(it) } ?: return null
    fun text(key: String): String? = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val approvalId = text("approvalId")
    if (approvalId.isNullOrBlank() || approvalId.length > 128 || approvalId.any { it.isISOControl() }) {
        return bad("Field \"approvalId\" must be the id of an approval the turn lists.")
    }
    val arguments = root["arguments"]
    if (arguments != null && arguments !is JsonObject && arguments !is JsonNull) {
        return bad("Field \"arguments\" must be a JSON object, the call's arguments as the approver changed them.")
    }
    val note = root["note"]?.takeUnless { it is JsonNull }?.let {
        text("note")?.takeIf { note -> oneLine(note, ApprovalRecord.MAX_NOTE_LENGTH) } ?: return bad(
            "Field \"note\" must be text of 1 to ${ApprovalRecord.MAX_NOTE_LENGTH} characters on one line, with no control " +
                "characters; nothing was recorded.",
        )
    }
    return when (text("decision")) {
        "approve" -> if (arguments is JsonObject) {
            try {
                if (note == null) {
                    ApprovalDecision.approve(approvalId, by = decider, arguments = arguments)
                } else {
                    ApprovalDecision.approve(approvalId, by = decider, arguments = arguments, note = note)
                }
            } catch (e: KaitConfigurationException) {
                call.respondError(
                    HttpStatusCode.BadRequest,
                    errorResponse(
                        "bad_request",
                        "Field \"arguments\" is longer or nested deeper than a tool call's arguments may be, and nothing " +
                            "was recorded. Send smaller arguments.",
                        retryable = false,
                        code = e.code,
                    ),
                )
                null
            }
        } else if (note == null) {
            ApprovalDecision.approve(approvalId, by = decider)
        } else {
            ApprovalDecision.approve(approvalId, by = decider, note = note)
        }
        "reject" -> {
            val message = text("message")
            if (message.isNullOrBlank()) return bad("Field \"message\" must say why, for a rejection.")
            if (message.length > ApprovalDecision.MAX_MESSAGE_LENGTH || message.any { it.isISOControl() }) {
                return bad(
                    "Field \"message\" must be at most ${ApprovalDecision.MAX_MESSAGE_LENGTH} characters on one line, " +
                        "with no control characters; nothing was recorded.",
                )
            }
            if (note == null) {
                ApprovalDecision.reject(approvalId, by = decider, message = message)
            } else {
                ApprovalDecision.reject(approvalId, by = decider, message = message, note = note)
            }
        }
        else -> bad("Field \"decision\" must be \"approve\" or \"reject\".")
    }
}

/** One reason's answer on the turn routes; see docs/ktor-errors.md, "Turn routes". */
private class TurnConflict(val status: HttpStatusCode, val type: String, val message: String, val retryable: Boolean)

/** The reasons that say what became of the run they name, which is true of no other run. */
private val ofOneRun = setOf(ExecutionConflictReason.RunFinished, ExecutionConflictReason.RunNotFound)

private fun turnConflict(conflict: ExecutionConflictException): TurnConflict? = when (conflict.reason) {
    ExecutionConflictReason.RunNotFound -> TurnConflict(
        HttpStatusCode.NotFound, "not_found",
        "No turn with this id is visible to you.", retryable = false,
    )
    ExecutionConflictReason.ApproverRefused -> TurnConflict(
        HttpStatusCode.Forbidden, "approver_refused",
        "You may not decide this approval, and no decision was recorded.", retryable = false,
    )
    ExecutionConflictReason.RunFinished -> TurnConflict(
        HttpStatusCode.Conflict, "run_finished",
        "This turn has finished and was not run again. It may have done its work, so read the conversation before " +
            "sending the message again.",
        retryable = false,
    )
    ExecutionConflictReason.ApprovalExpired -> TurnConflict(
        HttpStatusCode.Conflict, "approval_expired",
        "This approval expired and was not used. Resume the turn to tell the model, or start a new turn.", retryable = false,
    )
    ExecutionConflictReason.ApprovalDecided -> TurnConflict(
        HttpStatusCode.Conflict, "approval_decided",
        "This approval was already decided otherwise, and this decision was not recorded.", retryable = false,
    )
    ExecutionConflictReason.StepRunning -> if (conflict.step == null) {
        TurnConflict(
            HttpStatusCode.Conflict, "turn_running",
            "This turn is still at work in another request. Ask again later; no write runs twice.", retryable = true,
        )
    } else {
        TurnConflict(
            HttpStatusCode.Conflict, "step_running",
            "A write of this turn is still running in another request. Retry later; it never runs twice.", retryable = true,
        )
    }
    ExecutionConflictReason.StepOutcomeUnknown -> TurnConflict(
        HttpStatusCode.Conflict, "unknown_outcome",
        "A write of this turn may already have taken effect. Reconcile it by its idempotency key before acting again.",
        retryable = false,
    )
    ExecutionConflictReason.StopRequested -> TurnConflict(
        HttpStatusCode.Conflict, "stop_requested",
        "This turn was asked to stop, and its next step did not start. Resume it, or start a new turn.", retryable = false,
    )
    else -> null
}

/**
 * The turn routes' answer to [error]: [kaitHttpError] with an [ExecutionConflictException] mapped by its reason, marked
 * retryable only when repeating the request can succeed. A failure that finished the turn is not, and says to start a
 * new turn; one on a start route ([onStart]) is not either, since the run now exists, and says to resume the turn it
 * kept; and none is after a write ran in the request ([afterWrite]). A conflict that says another run than the turn's
 * [runId] finished or is missing, such as a child agent's, says nothing of the kind about the turn.
 */
internal fun turnHttpError(
    error: Throwable,
    afterWrite: Boolean,
    onStart: Boolean = false,
    runId: String? = null,
): Pair<HttpStatusCode, KaitErrorResponse> {
    val conflict = (error as? ExecutionConflictException)
        ?.takeIf { runId == null || it.runId == runId || it.reason !in ofOneRun }
        ?.let(::turnConflict)
    val (status, mapped) = if (conflict == null) {
        kaitHttpError(error)
    } else {
        conflict.status to errorResponse(conflict.type, conflict.message, retryable = conflict.retryable, code = (error as ExecutionConflictException).code)
    }
    val body = mapped.error
    var message = body.message
    var retryable = body.retryable
    if (retryable && !FailureRules.keepsTurn(error)) {
        retryable = false
        message += " This turn has finished, so repeating the request cannot succeed. Start a new turn with a new run id."
    }
    if (retryable && onStart) {
        retryable = false
        message += " The turn was kept: resume it (POST .../resume) instead of starting it again."
    }
    if (afterWrite) {
        retryable = false
        message += " A write tool already ran in this request, so repeating it could repeat that write."
    }
    if (message == body.message && retryable == body.retryable) return status to mapped
    return status to errorResponse(body.type, message, retryable = retryable, code = body.code)
}
