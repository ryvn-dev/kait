@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.spi.LoggingEventBuilder
import kotlin.time.Duration

private val retryLog: Logger = LoggerFactory.getLogger(RetryMiddleware::class.java)
private val toolLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.ToolCalls")
private val stepLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.DurableSteps")

private val Throwable.kaitCode: String? get() = (this as? KaitException)?.code

/** Adds the provider's id of the failed call, when [error] carries one. */
@OptIn(ExperimentalKaitApi::class)
private fun LoggingEventBuilder.addRequestId(error: Throwable): LoggingEventBuilder =
    (error as? ProviderException)?.requestId?.let { addKeyValue("requestId", it) } ?: this

internal fun logModelRetry(runId: String?, error: Throwable, attempt: Int, wait: Duration) {
    retryLog.atDebug()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("error", error::class.java.name)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .addRequestId(error)
        .log("Retrying a failed model call")
}

internal fun logModelRetriesExhausted(runId: String?, error: Throwable, attempts: Int) {
    retryLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .addRequestId(error)
        .setCause(error)
        .log("A model call failed on every attempt")
}

/** A retry not made: its wait is over `maxRetryAfter`, or would end after the run. */
internal fun logModelRetrySkipped(runId: String?, error: Throwable, attempts: Int, wait: Duration) {
    retryLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .addRequestId(error)
        .setCause(error)
        .log("Not retrying a failed model call: the wait is over maxRetryAfter or would outlive the run")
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
        .addRequestId(error)
        .setCause(error)
        .log("A tool call failed on every attempt")
}

internal fun logStepRetry(runId: String, step: StepKey, error: Throwable, attempt: Int, wait: Duration) {
    stepLog.atDebug()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("version", step.version)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("error", error::class.java.name)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .log("Running the block of a durable step again")
}

internal fun logStepRetriesExhausted(runId: String, step: StepKey, error: Throwable, attempts: Int) {
    stepLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("version", step.version)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .setCause(error)
        .log("The block of a durable step failed on every attempt; the step stays started")
}

internal fun logRecordRetry(runId: String, step: StepKey?, error: Throwable, attempt: Int, wait: Duration) {
    stepLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step?.id)
        .addKeyValue("version", step?.version)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .setCause(error)
        .log("The store failed while a step's outcome or a run event was recorded; trying again")
}

/** A `requireApproval(onlyWhen = ...)` condition that threw: the call needs a person. */
internal fun logConditionFailure(runId: String, tool: String, error: Exception) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("tool", tool)
        .addKeyValue("error", error::class.java.name)
        .setCause(error)
        .log("An approval condition failed; the call needs a person")
}

/** A `requireApproval(because = ...)` that threw: the approval is shown with a sentence that says so. */
internal fun logReasonFailure(runId: String, tool: String, error: Exception) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("tool", tool)
        .addKeyValue("error", error::class.java.name)
        .setCause(error)
        .log("The because of an approval failed; the approval is shown without its reason")
}

/** A rule over the turn whose earlier calls are no longer all in the history: the call needs a person. */
internal fun logUncountedCall(runId: String, tool: String) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("tool", tool)
        .log("The turn's earlier calls of a tool could not be counted; the call needs a person")
}

/**
 * The default report of a tool call whose failure the model reads: one WARN line. A [ToolException] is written for the
 * model and may name the arguments, so only its code is logged; any other failure is attached as the cause.
 */
internal fun logToolFailure(runId: String, tool: String, error: Throwable) {
    val line = toolLog.atWarn()
        .addKeyValue("runId", runId.ifEmpty { null })
        .addKeyValue("tool", tool)
        .addKeyValue("code", error.kaitCode ?: "KAIT-E104")
        .addKeyValue("error", error::class.java.name)
        .addRequestId(error)
    if (error !is ToolException) line.setCause(error)
    line.log("A tool call failed; the model reads an error result")
}
