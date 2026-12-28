@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.UnknownWhy
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.time.DurationUnit

private val log = LoggerFactory.getLogger("dev.ryvn.kait.ktor.KaitRoutes")

/** The longest wait asked for over a lease: a running write can end well before its own does. */
private const val MAX_LEASE_WAIT_SECONDS = 60L

private val waitsForLease = setOf("turn_running", "step_running")

/**
 * Logs [failure] at ERROR, with its cause, the run id when known and the body's type and code, when the routes answer it
 * with a 500: the body says only that the server failed, so the log is where the operator finds why.
 */
internal fun logServerFault(failure: Throwable, status: HttpStatusCode, body: KaitErrorResponse, runId: String?) {
    if (status != HttpStatusCode.InternalServerError) return
    log.atError()
        .addKeyValue("runId", runId)
        .addKeyValue("type", body.error.type)
        .addKeyValue("code", body.error.code)
        .setCause(failure)
        .log("A Kait route answered 500")
}

/** Logs a 500 the routes answer without an exception, such as a principal id longer than the routes accept. */
internal fun logServerFault(problem: String, body: KaitErrorResponse) {
    log.atError()
        .addKeyValue("type", body.error.type)
        .log("A Kait route answered 500: {}", problem)
}

/** Logs that the end of turn [runId] was not kept for its key: this request has the answer, a repeated one will not. */
internal fun logAnswerNotKept(failure: Throwable, runId: String) {
    log.atError()
        .addKeyValue("runId", runId)
        .setCause(failure)
        .log("The answer of a turn was not kept for its Idempotency-Key")
}

/**
 * Answers [failure] as [status] and [body], logged by [logServerFault] with the store's [runId] first; the body names
 * [clientRunId] ([inRun]), and a 429, a 503 and a retryable `turn_running` or `step_running` say when to retry
 * ([retryAfterOf]).
 */
internal suspend fun ApplicationCall.respondFailure(
    failure: Throwable,
    status: HttpStatusCode,
    body: KaitErrorResponse,
    runId: String? = null,
    clientRunId: String? = null,
) {
    logServerFault(failure, status, body, runId)
    retryAfterOf(failure, status, body)?.let { response.header(HttpHeaders.RetryAfter, it) }
    respondError(status, body.inRun(clientRunId))
}

/** [this] naming run [runId], unless there is none or the failure says no such run exists: a 404, or a start refused at capacity. */
internal fun KaitErrorResponse.inRun(runId: String?): KaitErrorResponse =
    if (runId == null || error.type == "not_found" || error.code == "KAIT-E131") {
        this
    } else {
        KaitErrorResponse(error.with(runId = runId))
    }

private val overAWrite = setOf("unknown_outcome", "step_running")

/**
 * [this] with why and since when the outcome of the write is unknown that [failure] tells of. It names neither the write's
 * key nor what a failed check said, which are the application's.
 */
internal fun KaitErrorResponse.saying(failure: Throwable): KaitErrorResponse {
    if (error.type !in overAWrite) return this
    val unknown = (failure as? ExecutionConflictException)?.unknown
        ?: (failure as? KaitException)?.toolCalls?.firstNotNullOfOrNull { it.unknown }
        ?: return this
    val why = when (unknown.why) {
        UnknownWhy.NoCheck -> "no_check"
        UnknownWhy.NothingFound -> "nothing_found"
        is UnknownWhy.CheckFailed -> "check_failed"
        UnknownWhy.StillRunning -> "still_running"
    }
    return KaitErrorResponse(error.with(why = why, since = unknown.since?.toString()))
}

/**
 * The `Retry-After` seconds of a [status] answer: for a 429 the provider's delay rounded up to whole seconds, none when
 * it gave none; for a 503, whose capacity frees as runs finish, 1 to 5 drawn evenly, so that clients refused together
 * do not come back together; for a retryable `turn_running` or `step_running` what is left at [now] of the lease in the
 * way, the run's or the one stored with the write, 1 to [MAX_LEASE_WAIT_SECONDS], none when the conflict carries no
 * lease end.
 */
internal fun retryAfterOf(
    failure: Throwable,
    status: HttpStatusCode,
    body: KaitErrorResponse,
    now: Instant = Instant.now(),
): String? = when (status) {
    HttpStatusCode.TooManyRequests -> (failure as? RateLimitException)?.retryAfter
        ?.toDouble(DurationUnit.SECONDS)
        ?.takeIf { it.isFinite() }
        ?.let { ceil(it).toLong().coerceAtLeast(1).toString() }
    HttpStatusCode.ServiceUnavailable -> Random.nextInt(1, 6).toString()
    HttpStatusCode.Conflict -> (failure as? ExecutionConflictException)?.leaseUntil
        ?.takeIf { body.error.type in waitsForLease && body.error.retryable }
        ?.let { Duration.between(now, it).plusNanos(999_999_999).seconds.coerceIn(1, MAX_LEASE_WAIT_SECONDS).toString() }
    else -> null
}
