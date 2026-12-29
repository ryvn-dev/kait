@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownWhy
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.spi.LoggingEventBuilder
import java.time.Instant
import kotlin.time.Duration

private val retryLog: Logger = LoggerFactory.getLogger(RetryMiddleware::class.java)
private val toolLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.ToolCalls")
private val stepLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.DurableSteps")
private val buildLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.AgentBuild")
private val fileLog: Logger = LoggerFactory.getLogger("dev.ryvn.kait.core.MessageFiles")

private val Throwable.kaitCode: String? get() = (this as? KaitException)?.code

/** Adds the provider's id of the failed call, when [error] carries one. */
@OptIn(ExperimentalKaitApi::class)
private fun LoggingEventBuilder.addRequestId(error: Throwable): LoggingEventBuilder =
    (error as? ProviderException)?.requestId?.let { addKeyValue("requestId", it) } ?: this

/** An agent with [writeTools] was built on an execution store, of class [store], in which the runtime finds no run leases. */
internal fun logStoreWithoutLeases(store: String, writeTools: List<String>) {
    buildLog.atWarn()
        .addKeyValue("store", store)
        .addKeyValue("writeTools", writeTools.joinToString())
        .log(
            "This agent can write, and its execution store has no run leases: a process that was taken for dead can go on " +
                "with a turn that another one continues, so both can make the same write, and recoverTurns refuses the store. " +
                "A store that wraps another with 'ExecutionStore by inner' loses the leases of the one inside: implement " +
                "RunLeases too, and forward withRunLease and checkRunLease to it (docs/stores.md, \"Wrapping a store\")",
        )
}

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

/** A message of run [runId]'s conversation names [file], whose bytes its file store no longer has; the model is told so in its place. */
internal fun logMessageFileGone(runId: String?, file: FileContentPart) {
    fileLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("fileRunId", file.run)
        .addKeyValue("fileId", file.id)
        .addKeyValue("mediaType", file.mediaType)
        .addKeyValue("bytes", file.bytes)
        .log(
            "A file of an earlier message is no longer in the agent's file store, so a model request goes without it. To keep the " +
                "files of a conversation, keep the runs that name them: deleteUnnamedFiles removes those of a run that is gone",
        )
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

/** A write of a turn that was not sent, because [earlier], a request for the same write, has no recorded end. */
internal fun logNotSentAgain(runId: String, step: StepKey, tool: String, earlier: UnsettledRequest) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("tool", tool)
        .addKeyValue("earlierRunId", earlier.runId)
        .addKeyValue("earlierStep", earlier.step.id)
        .log(
            "A write was not sent: an earlier request for it has no recorded end. Ask the other system by the earlier step's " +
                "idempotency key and record what it says with reconcileCompleted or reconcileFailed",
        )
}

internal fun logStepRetry(runId: String, step: StepKey, error: Throwable, attempt: Int, wait: Duration): Unit =
    logBlockRetry(runId, step, error, attempt, wait, "Running the block of a durable step again")

internal fun logReadRetry(runId: String, step: StepKey, error: Throwable, attempt: Int, wait: Duration): Unit =
    logBlockRetry(runId, step, error, attempt, wait, "Running the block of a read step again")

private fun logBlockRetry(runId: String, step: StepKey, error: Throwable, attempt: Int, wait: Duration, message: String) {
    stepLog.atDebug()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("version", step.version)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("error", error::class.java.name)
        .addKeyValue("attempt", attempt)
        .addKeyValue("delayMillis", wait.inWholeMilliseconds)
        .log(message)
}

internal fun logStepRetriesExhausted(runId: String, step: StepKey, error: Throwable, attempts: Int): Unit =
    logBlockExhausted(runId, step, error, attempts, "The block of a durable step failed on every attempt; the step stays started")

internal fun logReadRetriesExhausted(runId: String, step: StepKey, error: Throwable, attempts: Int): Unit =
    logBlockExhausted(runId, step, error, attempts, "The block of a read step failed on every attempt; the step is recorded as failed")

private fun logBlockExhausted(runId: String, step: StepKey, error: Throwable, attempts: Int, message: String) {
    stepLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("version", step.version)
        .addKeyValue("code", error.kaitCode)
        .addKeyValue("attempts", attempts)
        .setCause(error)
        .log(message)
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

/** The recorded write [step] whose outcome nobody knows, with what a person needs to settle it. */
internal fun logWriteUnknown(runId: String, step: StepKey, key: String, why: UnknownWhy, since: Instant?) {
    val event = if (why == UnknownWhy.StillRunning) stepLog.atDebug() else stepLog.atWarn()
    event
        .addKeyValue("runId", runId)
        .addKeyValue("step", step.id)
        .addKeyValue("version", step.version)
        .addKeyValue("key", key)
        .addKeyValue("why", why)
        .addKeyValue("since", since)
        .log(
            if (why == UnknownWhy.StillRunning) {
                "Another call of this recorded write is at work"
            } else {
                "The outcome of a recorded write is not known. Ask the other system by the key, then record what it says with " +
                    "reconcileCompleted or reconcileFailed, or call recordedWrite again with find"
            },
        )
}

/** Recorded write [id] of run [runId] that did not run, because its ids belong to other work: [why]. */
internal fun logWriteRefused(runId: String, id: String, why: String) {
    stepLog.atWarn().addKeyValue("runId", runId).addKeyValue("step", id).log("A recorded write was refused: {}", why)
}

/** Recorded write [id] is done, and its run could not be finished. */
internal fun logWriteNotFinished(runId: String, id: String, error: Exception) {
    stepLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("step", id)
        .addKeyValue("code", error.kaitCode)
        .setCause(error)
        .log("A recorded write is done, and its run could not be finished; the next call with its ids finishes it")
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

/** The model asked to read on in an output whose rest the run's store does not hand over: the model reads that it is not there. */
internal fun logOutputNotRead(runId: String, error: KaitException) {
    toolLog.atWarn()
        .addKeyValue("runId", runId)
        .addKeyValue("code", error.code)
        .setCause(error)
        .log("The execution store does not read the outputs it keeps; the model reads that the rest is gone")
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
