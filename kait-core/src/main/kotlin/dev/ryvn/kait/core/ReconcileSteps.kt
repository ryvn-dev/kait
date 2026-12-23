package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

/**
 * Experimental: records that the work of started step [step] of run [runId] was done, with [result], as the runtime
 * records it itself. The next `durableStep` call with that id and version returns [result] without running its block,
 * so pass the step's own result type; the next call of a tool that runs after approval gets [result] as the tool's
 * result, a string as it is and anything else as JSON.
 *
 * Call it only for a step whose owner you know is gone, or that started longer ago than your longest step takes, and
 * only with what the other system says about your idempotency key: Kait checks neither. A step an approval started is
 * its owner's until the `leaseUntil` in its intent, on the store's time.
 *
 * Only a started step is changed. A step that ended throws KAIT-E126 (`StepCompleted` or `StepFailed`), a step still
 * started in a finished run `RunFinished`, a run another writer changed meanwhile `StaleVersion`, a run this store does
 * not hold `RunNotFound`, and a step without a record, or one your own code started with `startStep` in a form of its
 * own, [IllegalArgumentException]; nothing is recorded then.
 * A leased run is reconciled inside [dev.ryvn.kait.RunLeases.withRunLease], as with [ExecutionStore.completeStep].
 */
@ExperimentalKaitApi
public suspend inline fun <reified T> ExecutionStore.reconcileCompleted(runId: String, step: StepKey, result: T): Unit =
    reconcileCompleted(runId, step, result, serializer<T>())

/** Experimental: [reconcileCompleted] with the [serializer] the step's `durableStep` call uses. */
@ExperimentalKaitApi
public suspend fun <T> ExecutionStore.reconcileCompleted(
    runId: String,
    step: StepKey,
    result: T,
    serializer: KSerializer<T>,
) {
    val started = startedStep(runId, step)
    val encoded = encodedResult(serializer, result)
    val payload = when (started.kind) {
        StepKind.Durable -> durableResultPayload(encoded)
        StepKind.Tool -> toolStepPayload(ToolCallOutcome.Completed, textOf(encoded))
    }
    recordOutcome(runId, step, "completed") { completeStep(runId, step, payload, started.runVersion) }
}

/**
 * Experimental: records that the work of started step [step] of run [runId] did not happen and will not, for [reason],
 * as the runtime records a failure itself. The next `durableStep` call with that id and version throws
 * [dev.ryvn.kait.DurableStepFailedException] (KAIT-E127) with [reason] and does not run its block; the next call of a
 * tool that runs after approval gets [reason] as the tool's failure. The step is not started again: to do the work,
 * raise its version once you are sure it did not happen.
 *
 * When to call it and what it refuses is as for [reconcileCompleted].
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.reconcileFailed(runId: String, step: StepKey, reason: String) {
    val started = startedStep(runId, step)
    val payload = when (started.kind) {
        StepKind.Durable -> durableFailurePayload(RECONCILED, code = null, message = reason)
        StepKind.Tool -> toolStepPayload(ToolCallOutcome.Failed, reason)
    }
    recordOutcome(runId, step, "failed") { failStep(runId, step, payload, started.runVersion) }
}

/** The failure type a step reconciled by [reconcileFailed] records, where the runtime records an exception's class. */
private const val RECONCILED = "Reconciled"

private enum class StepKind { Durable, Tool }

/** A started step to reconcile: which of the runtime's calls started it, and the run version it was read at. */
private class StartedStep(val kind: StepKind, val runVersion: Long)

@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.startedStep(runId: String, step: StepKey): StartedStep {
    val stored = loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
    val name = "Step '${step.id}' version ${step.version} of run '$runId'"
    val intent = when (val record = stored.stepRecord(step)) {
        is StepRecord.Started -> {
            if (stored.run.status == RunStatus.Finished) {
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version, step = step,
                )
            }
            record.intent
        }
        is StepRecord.Completed ->
            throw ExecutionConflictException(runId, ExecutionConflictReason.StepCompleted, step = step)
        is StepRecord.Failed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepFailed, step = step)
        null -> throw IllegalArgumentException(
            "$name was never started, so there is nothing to reconcile. Pass the id and version of a step in " +
                "loadRun(\"$runId\").outcomeUnknown. A write called outside a durable step has no step: ask the other " +
                "system by its idempotency key, and make the same call again under that key only once it says that the " +
                "write did not take effect; the run record lists it as uncertain until such a call completed.",
        )
    }
    val kind = kindOf(intent) ?: throw IllegalArgumentException(
        "$name was not started by durableStep or by a tool call that runs after approval, so its record is in a form " +
            "only your code knows. Record it with completeStep or failStep in that form.",
    )
    return StartedStep(kind, stored.run.version)
}

/** Which of the runtime's calls wrote [intent]; null for one written by the application. */
private fun kindOf(intent: JsonElement): StepKind? {
    fun names(key: String) = ((intent as? JsonObject)?.get(key) as? JsonPrimitive)?.isString == true
    return when {
        names("tool") -> StepKind.Tool
        names("step") && names("boundTo") -> StepKind.Durable
        else -> null
    }
}

/** What a tool call reads of a result [encoded] as JSON: a string's content, and the JSON of anything else. */
private fun textOf(encoded: JsonElement): String =
    if (encoded is JsonPrimitive && encoded.isString) encoded.content else encoded.toString()
