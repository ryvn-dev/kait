@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.RunRegistry
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Experimental: registers `POST [path]/{runId}`, which starts the run once in [runs] (202; 200 when the same request
 * attaches to it; 409 for a different one), and `GET [path]/{runId}/events`, which observes it as SSE from
 * `Last-Event-ID` or `?from=` without running anything. Run ids are namespaced under the principal like conversation
 * ids, so another principal's run is 404. [context] is resolved per start request; a disconnecting observer never
 * cancels the run. Registration throws KaitConfigurationException (KAIT-E226) when the plugin or principal resolver is missing or
 * [path] is invalid.
 */
@ExperimentalKaitApi
public fun <C> Route.kaitRuns(
    runs: RunRegistry<C>,
    context: suspend (ApplicationCall) -> C,
    path: String = "/runs",
) {
    val runtime = kaitRuntime("kaitRuns")
    requirePrincipalResolver(runtime, "kaitRuns", path)
    val base = normalizePath(path, "kaitRuns", "/runs")
    post("$base/{runId}") { if (requireJsonBody(call)) handleStart(call, runtime, runs, context) }
    get("$base/{runId}/events") { handleObserve(call, runtime, runs) }
}

/** Experimental: the registry run id the run routes use for [runId] of the authenticated [principalId], for your own routes such as one that cancels a run; throws IllegalArgumentException for a blank argument. */
@ExperimentalKaitApi
public fun runIdFor(principalId: String, runId: String): String {
    require(principalId.isNotBlank()) {
        "runIdFor principalId must not be blank: pass the authenticated principal id, not an empty or missing identity."
    }
    require(runId.isNotBlank()) { "runIdFor runId must not be blank: pass the run id from the route." }
    return principalScopedId("runIdFor", principalId, runId)
}

/**
 * Experimental: [runIdFor] in [tenant], the run id the run and turn routes use for [runId] of [principalId] when the
 * plugin's `tenantOf` resolves [tenant], a tenant named `kait-ktor` included: the same principal id in two tenants never
 * shares a run. Throws IllegalArgumentException for a blank argument.
 */
@ExperimentalKaitApi
public fun runIdFor(principalId: String, runId: String, tenant: String): String {
    requireTenant("runIdFor", tenant)
    return ScopedIds.inTenant(tenant, runIdFor(principalId, runId))
}

/**
 * Experimental: the registry run id the run routes use for [runId] of a request with no principal, which they accept
 * only when the plugin's `allowAnonymous` is true. All anonymous callers share this namespace, so use it only in a
 * route that applies the same rule: no principal and anonymous access allowed. Throws IllegalArgumentException for a
 * blank [runId].
 */
@ExperimentalKaitApi
public fun anonymousRunIdFor(runId: String): String {
    require(runId.isNotBlank()) { "anonymousRunIdFor runId must not be blank: pass the run id from the route." }
    return ScopedIds.ofAnonymous(runId)
}

private suspend fun <C> handleStart(
    call: ApplicationCall,
    runtime: KaitRuntime,
    runs: RunRegistry<C>,
    context: suspend (ApplicationCall) -> C,
) {
    val prepared = when (val prepared = prepare(call, runtime)) {
        is Rejected -> return call.respondError(prepared.status, prepared.error)
        is Prepared.Ready -> prepared
    }
    val runId = call.parameters["runId"]
    if (!isValidRunId(runId)) return call.respondError(HttpStatusCode.BadRequest, invalidRunId())
    val runContext = try {
        resolved("context") { context(call) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return call.respondFailure(e, HttpStatusCode.InternalServerError, internalError())
    }
    val scopedRunId = prepared.caller.scoped(runId)
    val started = try {
        runs.start(prepared.request.message, runContext, scopedRunId, prepared.conversationId)
    } catch (e: KaitException) {
        val (status, error) = e.toHttpError()
        return call.respondFailure(e, status, error, scopedRunId, clientRunId = runId)
    }
    call.respondText(
        buildJsonObject {
            put("runId", runId)
            put("started", started)
        }.toString(),
        ContentType.Application.Json,
        if (started) HttpStatusCode.Accepted else HttpStatusCode.OK,
    )
}

private suspend fun handleObserve(
    call: ApplicationCall,
    runtime: KaitRuntime,
    runs: RunRegistry<*>,
) {
    val caller = when (val identified = identify(call, runtime)) {
        is Rejected -> return call.respondError(identified.status, identified.error)
        is Caller -> identified
    }
    val runId = call.parameters["runId"]
    if (!isValidRunId(runId)) return call.respondError(HttpStatusCode.BadRequest, invalidRunId())
    val fromSequence = fromSequence(call) ?: return call.respondError(
        HttpStatusCode.BadRequest,
        errorResponse(
            "bad_request",
            "Last-Event-ID or the from query parameter must be a sequence number of this run, 0 or greater. " +
                "Send the id of the last event you received, or from=0 to read the run from its start.",
            retryable = false,
        ),
    )
    val flow = try {
        runs.observe(caller.scoped(runId), fromSequence)
    } catch (e: IllegalArgumentException) {
        return call.respondError(
            HttpStatusCode.BadRequest,
            errorResponse(
                "bad_request",
                "This run has not sent an event with that sequence yet. Send the id of the last event you received.",
                retryable = false,
            ),
        )
    } ?: return call.respondError(
        HttpStatusCode.NotFound,
        errorResponse(
            "not_found",
            "No run with this id is visible to you. Start it with POST first; a finished run is kept only for a while.",
            retryable = false,
        ),
    )
    call.respondAgentSse(runtime, flow, eventIds = true, runId = runId)
}

private fun fromSequence(call: ApplicationCall): Long? {
    call.request.headers["Last-Event-ID"]?.let { lastEventId ->
        val last = lastEventId.trim().toLongOrNull() ?: return null
        return if (last >= 0 && last < Long.MAX_VALUE) last + 1 else null
    }
    val from = call.request.queryParameters["from"] ?: return 0
    return from.toLongOrNull()?.takeIf { it >= 0 }
}

@OptIn(kotlin.contracts.ExperimentalContracts::class)
internal fun isValidRunId(runId: String?): Boolean {
    kotlin.contracts.contract { returns(true) implies (runId != null) }
    return runId != null && runId.isNotBlank() && runId.length <= 128 && runId.none { it.isISOControl() }
}

internal fun invalidRunId(): KaitErrorResponse = errorResponse(
    "bad_request",
    "Path segment runId must be 1 to 128 characters with no control characters. " +
        "Use the id of the request's intent, such as a booking id.",
    retryable = false,
)
