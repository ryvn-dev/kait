package dev.ryvn.kait.core

import dev.ryvn.kait.KaitException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration

private val retryLog: Logger = LoggerFactory.getLogger(RetryMiddleware::class.java)
private val toolLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.ToolCalls")

private val Throwable.kaitCode: String? get() = (this as? KaitException)?.code

internal fun logModelRetry(runId: String?, error: Throwable, attempt: Int, wait: Duration) {
    retryLog.atDebug()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("error", error::class.java.name)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .log("Retrying a failed model call")
}

internal fun logModelRetriesExhausted(runId: String?, error: Throwable, attempts: Int) {
    retryLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .setCause(error)
        .log("A model call failed on every attempt")
}

internal fun logToolRetry(runId: String?, tool: String, error: Throwable, attempt: Int, wait: Duration) {
    toolLog.atDebug()
        .addKeyValue("runId", runId)
        .addKeyValue("tool", tool)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("error", error::class.java.name)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .log("Retrying a failed tool call")
}

internal fun logToolRetriesExhausted(runId: String?, tool: String, error: Throwable, attempts: Int) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("tool", tool)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .setCause(error)
        .log("A tool call failed on every attempt")
}

internal fun logWithheldToolFailure(runId: String, tool: String, error: Throwable) {
    if (error is KaitException) return
    toolLog.atWarn()
        .addKeyValue("runId", runId.ifEmpty { null })
        .addKeyValue("tool", tool)
        .addKeyValue("code", "KAIT-E104")
        .setCause(error)
        .log("A tool call failed; the model was told only that it failed")
}
