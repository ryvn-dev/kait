package dev.ryvn.kait.ktor

import dev.ryvn.kait.RateLimitException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import org.slf4j.LoggerFactory
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.time.DurationUnit

private val log = LoggerFactory.getLogger("dev.ryvn.kait.ktor.KaitRoutes")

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

/**
 * Answers [failure] as [status] and [body], logged by [logServerFault] with the store's [runId] first; the body names
 * [clientRunId] ([inRun]), and a 429 or 503 says when to retry ([retryAfterOf]).
 */
internal suspend fun ApplicationCall.respondFailure(
    failure: Throwable,
    status: HttpStatusCode,
    body: KaitErrorResponse,
    runId: String? = null,
    clientRunId: String? = null,
) {
    logServerFault(failure, status, body, runId)
    retryAfterOf(failure, status)?.let { response.header(HttpHeaders.RetryAfter, it) }
    respondError(status, body.inRun(clientRunId))
}

/** [this] naming run [runId], unless there is none or the failure says no such run exists: a 404, or a start refused at capacity. */
@OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)
internal fun KaitErrorResponse.inRun(runId: String?): KaitErrorResponse =
    if (runId == null || error.type == "not_found" || error.code == "KAIT-E131") {
        this
    } else {
        KaitErrorResponse(KaitError(error.type, error.message, error.retryable, error.code, runId))
    }

/**
 * The `Retry-After` seconds of a [status] answer: for a 429 the provider's delay rounded up to whole seconds, none when
 * it gave none; for a 503, whose capacity frees as runs finish, 1 to 5 drawn evenly, so that clients refused together
 * do not come back together.
 */
internal fun retryAfterOf(failure: Throwable, status: HttpStatusCode): String? = when (status) {
    HttpStatusCode.TooManyRequests -> (failure as? RateLimitException)?.retryAfter
        ?.toDouble(DurationUnit.SECONDS)
        ?.takeIf { it.isFinite() }
        ?.let { ceil(it).toLong().coerceAtLeast(1).toString() }
    HttpStatusCode.ServiceUnavailable -> Random.nextInt(1, 6).toString()
    else -> null
}
