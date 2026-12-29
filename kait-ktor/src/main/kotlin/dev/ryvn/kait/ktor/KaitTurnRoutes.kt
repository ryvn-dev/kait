@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.approvalByReference
import dev.ryvn.kait.decide
import dev.ryvn.kait.decideAsApprover
import dev.ryvn.kait.manifest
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
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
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
 *
 * With [idempotencyKeys], the agent's own execution store, the two start routes read the `Idempotency-Key` header: a
 * request sent again with its key gets the answer the turn ended with, goes on with a turn that is still open as a resume
 * does, and never starts a second one. While another request runs the turn or saves its answer it is 409 `turn_running` with
 * `Retry-After`, and a key sent with another request is 422 `idempotency_key_reused` (KAIT-E290). Keys belong to the principal and the
 * tenant, and are kept with the answers until the store's finished runs are deleted. Null, the default, ignores the header.
 *
 * [context] is resolved per start and resume request. Registration throws KaitConfigurationException (KAIT-E226) when the plugin or
 * its principal resolver is missing, [path] or [approvalsPath] is invalid or the two are the same, or [idempotencyKeys] is
 * given and that store or the agent's execution store has no run leases.
 */
@ExperimentalKaitApi
public fun <C> Route.kaitTurns(
    agent: Agent<C>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/turns",
    approvalsPath: String = "/approvals",
    idempotencyKeys: ExecutionStore? = null,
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
    requireRegistration(idempotencyKeys == null || idempotencyKeys is RunLeases && hasRunLeases(agent)) {
        "kaitTurns(\"$path\") was given idempotencyKeys, but that store or the execution store of its agent has no run leases, so a " +
            "repeated request could not tell a turn at work from one whose process is gone. Set executionStore = store in " +
            "createAgent { ... }, a JdbcExecutionStore or InMemoryExecutionStore, and pass the same store here: " +
            "idempotencyKeys = store. A store of yours that wraps one has to implement RunLeases and forward to it."
    }
    val turns = TurnRoutes(agent, context, runtime, (idempotencyKeys as? RunLeases)?.let(::IdempotencyKeys))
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

private fun hasRunLeases(agent: Agent<*>): Boolean =
    (agent.manifest()["stores"] as? JsonObject)?.get("leases") == JsonPrimitive(true)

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

/** Where a turn is in its store. */
private enum class TurnProgress { NotStarted, Open, AwaitingDecision, Finished }

/** What a start request with a key comes to before its turn runs. */
private sealed interface KeyedStart {
    /** The answer is there. */
    class Answered(val answer: KeptAnswer) : KeyedStart

    /** The key was sent with another request before. */
    object OtherRequest : KeyedStart

    /** The run id was used without this key, so the start refuses it as it does for a request without one. */
    object RunIdTaken : KeyedStart

    /** The turn may run, and its end is kept as [answerId]. */
    class Run(val answerId: String) : KeyedStart
}

/**
 * Where the end of a turn that a request runs is kept: as [answerId], null for a turn started without a key. [ofRequest] says
 * that the request itself sent the key, so it goes on with a turn that began before, and an answer that is there is its own.
 */
private class KeptAs(val ofRequest: Boolean, val answerId: String?)

private val notKept = KeptAs(ofRequest = false, answerId = null)

/** What a request that runs a turn answers: what the turn came to, or the answer kept for its key. */
private sealed interface Outcome {
    class Ran(val turn: Turn) : Outcome

    class Kept(val answer: KeptAnswer) : Outcome
}

private class TurnRoutes<C>(
    private val agent: Agent<C>,
    private val context: suspend (ApplicationCall) -> C,
    private val runtime: KaitRuntime,
    private val keys: IdempotencyKeys?,
) {
    suspend fun start(call: ApplicationCall, stream: Boolean) {
        val turn = turnCaller(call) ?: return
        val request = when (val prepared = prepareChat(call, turn.caller, runtime)) {
            is Rejected -> return call.respondError(prepared.status, prepared.error)
            is Prepared.Ready -> prepared
        }
        val header = if (keys == null) null else idempotencyKeyIn(call.request.headers.getAll(IDEMPOTENCY_KEY).orEmpty())
        header?.problem?.let {
            return call.respondError(HttpStatusCode.BadRequest, errorResponse("bad_request", it, retryable = false))
        }
        val turnContext = contextOf(call) ?: return
        val key = header?.key
        if (keys == null || key == null) return runTurn(call, turn, turnContext, stream, request, notKept)
        val next = try {
            keyedStart(keys, turn.caller.scoped(key), turn, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false, runId = turn.runId)
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        when (next) {
            is KeyedStart.Answered -> call.respondKept(next.answer, stream)
            KeyedStart.OtherRequest -> call.respondError(HttpStatusCode.UnprocessableEntity, idempotencyKeyReused())
            KeyedStart.RunIdTaken -> runTurn(call, turn, turnContext, stream, request, notKept)
            is KeyedStart.Run -> runTurn(call, turn, turnContext, stream, request, KeptAs(ofRequest = true, next.answerId))
        }
    }

    /** Records [request] of [turn] under [key], unless it is there, and says what it comes to. */
    private suspend fun keyedStart(keys: IdempotencyKeys, key: String, turn: TurnCaller, request: Prepared.Ready): KeyedStart {
        val asked = KeyedRequest(turn.runId, request.request.message, request.conversationId)
        val known = keys.requestOf(key) ?: when (progressOf(turn)) {
            TurnProgress.NotStarted -> keys.claim(key, asked)
            else -> keys.requestOf(key) ?: return KeyedStart.RunIdTaken
        }
        if (known != asked) return KeyedStart.OtherRequest
        val answerId = keys.answerId(key, asked)
        keys.answer(answerId)?.let { return KeyedStart.Answered(it) }
        if (keys.link(turn.runId, answerId)) return KeyedStart.Run(answerId)
        if (progressOf(turn) != TurnProgress.NotStarted) return KeyedStart.RunIdTaken
        throw ExecutionConflictException(turn.runId, ExecutionConflictReason.StaleVersion)
    }

    private suspend fun progressOf(turn: TurnCaller): TurnProgress = try {
        if (agent.pendingApprovals(turn.runId, turn.owner).isEmpty()) TurnProgress.Open else TurnProgress.AwaitingDecision
    } catch (e: ExecutionConflictException) {
        when {
            e.runId != turn.runId -> TurnProgress.Open
            e.reason == ExecutionConflictReason.RunNotFound -> TurnProgress.NotStarted
            e.reason == ExecutionConflictReason.RunFinished -> TurnProgress.Finished
            else -> throw e
        }
    }

    /** Starts [turn] with [request], or resumes it without one, and answers what it came to. */
    private suspend fun runTurn(
        call: ApplicationCall,
        turn: TurnCaller,
        turnContext: C,
        stream: Boolean,
        request: Prepared.Ready?,
        kept: KeptAs,
    ) {
        val writes = WritesInRequest()
        val errorOf = { error: Exception ->
            turnHttpError(error, afterWrite = writes.called, onStart = request != null && !kept.ofRequest, runId = turn.runId)
        }
        if (stream) {
            return call.respondTurnSse(turn, writes, errorOf, kept) { send ->
                outcomeOf(turn, turnContext, request, kept, errorOf, send)
            }
        }
        val outcome = try {
            withContext(writes.recorder) { outcomeOf(turn, turnContext, request, kept, errorOf, progress = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = errorOf(e)
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        when (outcome) {
            is Outcome.Kept -> call.respondKept(outcome.answer, stream = false)
            is Outcome.Ran -> call.respondJson(turnJson(turn.clientRunId, outcome.turn, runtime.exposeToolPayloads))
        }
    }

    /**
     * Runs [turn] and returns what it came to. For a key, no other request with it runs the turn or is told that it is over
     * from before the turn starts until its end is kept.
     */
    private suspend fun outcomeOf(
        turn: TurnCaller,
        turnContext: C,
        request: Prepared.Ready?,
        kept: KeptAs,
        errorOf: (Exception) -> Pair<HttpStatusCode, KaitErrorResponse>,
        progress: (suspend (String) -> Unit)?,
    ): Outcome {
        val answerId = kept.answerId
        if (keys == null || answerId == null) return Outcome.Ran(agentTurn(turn, turnContext, request, progress))
        return try {
            keys.holding(answerId, turn.runId) {
                val at = if (kept.ofRequest) progressOf(turn) else TurnProgress.Open
                val stopped = if (kept.ofRequest) stoppedAt(turn, at) else null
                if (stopped != null) return@holding Outcome.Kept(stopped)
                try {
                    val ended = agentTurn(turn, turnContext, request.takeIf { at == TurnProgress.NotStarted }, progress)
                    keepEnd(turn, answerId, ended)
                    Outcome.Ran(ended)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    keepFailure(turn, answerId, e, errorOf(e))
                    throw e
                }
            }
        } catch (e: ExecutionConflictException) {
            val over = kept.ofRequest && e.reason == ExecutionConflictReason.RunFinished && e.runId == turn.runId
            Outcome.Kept((if (over) keys.answer(answerId) else null) ?: throw e)
        }
    }

    /**
     * The answer of a turn that a stop ended, or that a resumable one brought to rest: only a resume wakes it, not a client
     * that asks again.
     */
    private suspend fun stoppedAt(turn: TurnCaller, at: TurnProgress): KeptAnswer? {
        if (at != TurnProgress.Open && at != TurnProgress.Finished) return null
        val stop = keys?.stopOf(turn.runId, finished = at == TurnProgress.Finished) ?: return null
        return KeptAnswer(HttpStatusCode.OK, stopJson(turn.clientRunId, "stopped", stop).toString())
    }

    /** The turn that [request] starts, or a resume without one, its events sent to [progress] as they come when it is given. */
    private suspend fun agentTurn(
        turn: TurnCaller,
        turnContext: C,
        request: Prepared.Ready?,
        progress: (suspend (String) -> Unit)?,
    ): Turn {
        val message = request?.request?.message
        if (progress == null) {
            if (message == null) return agent.resume(turn.runId, turnContext, turn.owner)
            return agent.start(message, turnContext, turn.runId, request.conversationId, turn.owner)
        }
        val events = if (message == null) {
            agent.streamResume(turn.runId, turnContext, turn.owner)
        } else {
            agent.streamTurn(message, turnContext, turn.runId, request.conversationId, turn.owner)
        }
        var ended: Turn? = null
        events.collect { item ->
            when (item) {
                is TurnEvent.Progress -> progress(item.event.toSse(runtime.exposeToolPayloads, eventIds = false))
                is Turn -> ended = item
            }
        }
        return checkNotNull(ended) { "The stream of a turn ended without what the turn came to." }
    }

    /**
     * Keeps [body] as the end of [turn]. The turn has ended whatever becomes of this, so a request that was cancelled
     * meanwhile still keeps it, and what the store throws is logged.
     */
    private suspend fun keep(
        turn: TurnCaller,
        answerId: String,
        status: HttpStatusCode,
        body: String,
        unless: suspend () -> Boolean = { false },
    ) {
        withContext(NonCancellable) {
            try {
                if (!unless()) keys?.keep(answerId, turn.runId, KeptAnswer(status, body))
            } catch (e: Exception) {
                logAnswerNotKept(e, turn.runId)
            }
        }
    }

    private suspend fun keepEnd(turn: TurnCaller, answerId: String, end: Turn) {
        if (end is Turn.Completed || end is Turn.Stopped && !end.request.resumable) {
            keep(turn, answerId, HttpStatusCode.OK, turnJson(turn.clientRunId, end, runtime.exposeToolPayloads).toString())
        }
    }

    /** Keeps [answer], the one to [failure], when that finished [turn]; a turn it left open can still come to its answer. */
    private suspend fun keepFailure(
        turn: TurnCaller,
        answerId: String,
        failure: Exception,
        answer: Pair<HttpStatusCode, KaitErrorResponse>,
    ) {
        if (FailureRules.keepsTurn(failure)) return
        val (status, body) = answer
        keep(turn, answerId, status, kaitJson.encodeToString(body.inRun(turn.clientRunId))) { progressOf(turn) != TurnProgress.Finished }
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
        val answerId = try {
            keys?.answerIdOf(turn.runId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val (status, error) = turnHttpError(e, afterWrite = false, runId = turn.runId)
            return call.respondFailure(e, status, error, turn.runId, turn.clientRunId)
        }
        runTurn(call, turn, turnContext, stream, request = null, KeptAs(ofRequest = false, answerId))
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
        resolved("context") { context(call) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        call.respondFailure(e, HttpStatusCode.InternalServerError, internalError())
        null
    }

    /** Answers with the events that [run] sends and then the one of the outcome it returns. */
    private suspend fun ApplicationCall.respondTurnSse(
        turn: TurnCaller,
        writes: WritesInRequest,
        errorOf: (Exception) -> Pair<HttpStatusCode, KaitErrorResponse>,
        kept: KeptAs,
        run: suspend (send: suspend (String) -> Unit) -> Outcome,
    ) {
        suspend fun sendTo(send: suspend (String) -> Unit) = when (val outcome = run(send)) {
            is Outcome.Kept -> send(outcome.answer.toSse())
            is Outcome.Ran -> send(sseEvent("turn", turnJson(turn.clientRunId, outcome.turn, runtime.exposeToolPayloads).toString()))
        }
        // The lease of an answer runs the turn in a coroutine of its own, which only a channel may take events from.
        val events = if (kept.answerId == null) flow { sendTo(::emit) } else channelFlow { sendTo(::send) }.buffer(Channel.RENDEZVOUS)
        respondSse {
            writeSseOf(
                events,
                runtime.heartbeatInterval,
                { error, _ -> errorOf(error) },
                { null },
                { it },
                { chunk ->
                    writeStringUtf8(chunk)
                    flush()
                },
                turn.runId,
                errorRunId = turn.clientRunId,
                writes,
            )
        }
    }
}

/** The event that ends a stream with this answer. */
private fun KeptAnswer.toSse(): String = sseEvent(if (status == HttpStatusCode.OK) "turn" else "error", body)

private suspend fun ApplicationCall.respondSse(write: suspend ByteWriteChannel.() -> Unit) {
    response.header(HttpHeaders.CacheControl, "no-cache")
    response.header("X-Accel-Buffering", "no")
    respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) { write() }
}

/** Answers [answer] again, marked as such: as it was sent, or for a [stream] as the event that ends one. */
private suspend fun ApplicationCall.respondKept(answer: KeptAnswer, stream: Boolean) {
    response.header(IDEMPOTENT_REPLAYED, "true")
    if (!stream) return respondText(answer.body, ContentType.Application.Json, answer.status)
    respondSse {
        writeStringUtf8(": connected\n\n")
        writeStringUtf8(answer.toSse())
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
        conflict.status to
            errorResponse(conflict.type, conflict.message, retryable = conflict.retryable, code = (error as ExecutionConflictException).code)
                .saying(error)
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
    return status to KaitErrorResponse(body.with(message = message, retryable = retryable))
}
