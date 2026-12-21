package dev.ryvn.kait.ktor

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import org.slf4j.LoggerFactory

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

/** Answers [failure] as [status] and [body], logged by [logServerFault] first. */
internal suspend fun ApplicationCall.respondFailure(
    failure: Throwable,
    status: HttpStatusCode,
    body: KaitErrorResponse,
    runId: String? = null,
) {
    logServerFault(failure, status, body, runId)
    respondError(status, body)
}
