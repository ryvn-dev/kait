package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalRecord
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
 * Call it only with what the other system confirms for your idempotency key, which Kait does not check. That the work was
 * done stays true whatever the step's owner still does, so it is recorded at once: an owner that comes back finds the step
 * ended and records nothing.
 *
 * Only a started step is changed. A step that ended throws KAIT-E126 (`StepCompleted` or `StepFailed`), a step still
 * started in a finished run `RunFinished`, a run another writer changed meanwhile `StaleVersion`, a run this store does
 * not hold `RunNotFound`, a step that `readStep` recorded, which is never left started, KAIT-E133, and a step without a
 * record, or one your own code started with `startStep` in a form of its own, [IllegalArgumentException]; nothing is
 * recorded then. A turn step throws KAIT-E255 while the store has the run of its turn, because the run scope records what
 * the turn came to; once that run is gone, [result] is the answer the step returns.
 * A leased run is reconciled under its lease, which this call takes when the caller holds none: while another worker
 * holds it, nothing is recorded and KAIT-E126 is `StepRunning`, with the end of that lease in `leaseUntil`.
 *
 * Pass [by], who settled it, and [note], what they saw, to have them kept in the step's end with the store's time; read them
 * with [settledBy]. Each is stored as given, 1 to 1000 characters on one line, through the store's content codec when it has
 * one, for as long as the run is kept: put no secret there. No model reads them.
 */
@ExperimentalKaitApi
public suspend inline fun <reified T> ExecutionStore.reconcileCompleted(
    runId: String,
    step: StepKey,
    result: T,
    by: String? = null,
    note: String? = null,
): Unit = reconcileCompleted(runId, step, result, serializer<T>(), by, note)

/** Experimental: [reconcileCompleted] with the [serializer] the step's `durableStep` call uses. */
@ExperimentalKaitApi
public suspend fun <T> ExecutionStore.reconcileCompleted(
    runId: String,
    step: StepKey,
    result: T,
    serializer: KSerializer<T>,
    by: String? = null,
    note: String? = null,
) {
    requireSettler(by, note)
    underOwnLease(runId) {
        val started = startedStep(runId, step)
        val encoded = encodedResult(serializer, result)
        val payload = when (started.kind) {
            StepKind.Durable -> durableResultPayload(encoded)
            StepKind.Tool, StepKind.Turn -> toolStepPayload(ToolCallOutcome.Completed, textOf(encoded))
            StepKind.Read -> throw neverStarted(step)
        }.settled(by, note) { now() }
        recordOutcome(runId, step, "completed") { completeStep(runId, step, payload, started.runVersion) }
    }
}

/**
 * Experimental: records that the work of started step [step] of run [runId] did not happen and will not, for [reason],
 * as the runtime records a failure itself. The next `durableStep` call with that id and version throws
 * [dev.ryvn.kait.DurableStepFailedException] (KAIT-E127) with [reason] and does not run its block; the next call of a
 * tool that runs after approval gets [reason] as the tool's failure. The step is not started again: to do the work,
 * raise its version once you are sure it did not happen.
 *
 * Call it only for a step whose owner you know is gone, or that started longer ago than your longest step takes: until then
 * "not found" is not yet an answer, because the call can still arrive. A write call of a turn, and a step an approval
 * started, may take effect until the `leaseUntil` in its intent, on the store's time: the run timeout of the agent and a
 * margin, or the `lease` its approval sets. In a leased run, which every new turn has on a store with leases, KAIT-E126 is
 * `StepRunning` before that, with the step and the time in `leaseUntil`; [reconcileCompleted] is accepted then too.
 *
 * [reason] is for whoever made the call, a model included; [by] and [note] are for your records, as for [reconcileCompleted],
 * and what else it refuses is as there.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.reconcileFailed(
    runId: String,
    step: StepKey,
    reason: String,
    by: String? = null,
    note: String? = null,
) {
    requireSettler(by, note)
    underOwnLease(runId) {
        val started = startedStep(runId, step)
        val payload = when (started.kind) {
            StepKind.Durable, StepKind.Turn -> durableFailurePayload(RECONCILED, code = null, message = reason)
            StepKind.Tool -> toolStepPayload(ToolCallOutcome.Failed, reason)
            StepKind.Read -> throw neverStarted(step)
        }.settled(by, note) { now() }
        recordOutcome(runId, step, "failed") { failStep(runId, step, payload, started.runVersion) }
    }
}

/** Checks who settled a step by the rule that [requireNote] has for the [note]. */
@OptIn(ExperimentalKaitApi::class)
private fun requireSettler(by: String?, note: String?) {
    require(by == null || by.isNotBlank() && by.length <= ApprovalRecord.MAX_NOTE_LENGTH && by.none { it.isISOControl() }) {
        "by must be text of 1 to ${ApprovalRecord.MAX_NOTE_LENGTH} characters on one line, with no control characters; got " +
            "${by?.length} characters. Pass the name or the id of who settled it, or leave it out."
    }
    note?.let(::requireNote)
}

/** The failure type a step reconciled by [reconcileFailed] records, where the runtime records an exception's class. */
private const val RECONCILED = "Reconciled"

/** A started step to reconcile: which of the runtime's calls started it, and the run version it was read at. */
private class StartedStep(val kind: StepKind, val runVersion: Long)

@OptIn(ExperimentalKaitApi::class)
private suspend fun ExecutionStore.startedStep(runId: String, step: StepKey): StartedStep {
    val stored = loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
    val name = "Step '${step.id}' version ${step.version} of run '$runId'"
    val started = stored.reconcilableRecord(step)
    val intent = when (started) {
        is StepRecord.Started -> {
            if (stored.run.status == RunStatus.Finished) {
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version, step = step,
                )
            }
            started.intent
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
    val kind = kindOfIntent(intent) ?: throw IllegalArgumentException(
        "$name was not started by durableStep or by a tool call that runs after approval, so its record is in a form " +
            "only your code knows. Record it with completeStep or failStep in that form.",
    )
    if (kind == StepKind.Turn) {
        val turn = (intent as? JsonObject).textField("turn")?.let { loadRun(it) }
        if (turn != null) throw turnStillOpen(runId, step, turn.run.runId, turn.run.status, "Reconciling", otherwise = "")
    }
    return StartedStep(kind, stored.run.version)
}

@OptIn(ExperimentalKaitApi::class)
private fun neverStarted(step: StepKey) = IllegalStateException("Read step '${step.id}' has a start, and readStep records none.")

/** What a tool call reads of a result [encoded] as JSON: a string's content, and the JSON of anything else. */
private fun textOf(encoded: JsonElement): String =
    if (encoded is JsonPrimitive && encoded.isString) encoded.content else encoded.toString()
