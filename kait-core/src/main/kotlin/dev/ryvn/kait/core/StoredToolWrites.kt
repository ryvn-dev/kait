@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import kotlinx.serialization.json.JsonObject

/**
 * Experimental: the writes of this run that have a step, with how each ended, in the order of [StoredRun.steps]: the
 * writes of its turn and those of `callAfterApproval`. It reads what is stored and asks no tool, so it answers for a run
 * whose process is gone.
 *
 * - [ToolCallOutcome.Completed]: the handler returned, or someone recorded so with `reconcileCompleted`.
 * - [ToolCallOutcome.Unknown]: the write was started and has no recorded end. It may have taken effect, or may still run
 *   in the process that started it, until [RunToolCall.unknown]'s `leaseUntil`: a stored run has no clock to say which. Ask
 *   the other system by [RunToolCall.idempotencyKey], then record what it says with
 *   `reconcileCompleted(runId, write.step, ...)` or `reconcileFailed`.
 * - [ToolCallOutcome.Rejected] without [RunToolCall.handlerCalled]: refused by a person, or because its approval expired
 *   or no longer fitted the call.
 *
 * Not in the list: reads, a write refused before it needed a step, the blocks of `durableStep` and `readStep`, writes
 * inside handlers, and the writes of a child agent, which are in the child's own run. [RunToolCall.content] is what the
 * step holds of the result; the whole text of a cut one is read with `stepOutput`. A step does not hold the id the
 * model gave the call, so [RunToolCall.toolCallId] is null. A refused call whose tool nothing stored names, as an earlier
 * version could leave one, is left out: it wrote nothing.
 */
@ExperimentalKaitApi
public fun StoredRun.toolWrites(): List<RunToolCall> = steps.mapNotNull(::toolWrite)

private fun StoredRun.toolWrite(record: StepRecord): RunToolCall? {
    if (record.kind != StepKind.Tool || record.isReadCall) return null
    val tool = record.intentText("tool")
        ?: (record.end as? JsonObject).textField("tool")
        ?: approvals.lastOrNull { it.binding.step == record.step }?.binding?.toolName
        ?: return null
    val end = record.toolEnd(callId = "")
    return RunToolCall(run.runId, record.step, tool, writes = true, end?.result?.outcome ?: ToolCallOutcome.Unknown, record.intent != null)
        .withIdempotencyKey(record.intentText("idempotencyKey"))
        .withContent(end?.result?.content).withFullLength(end?.full?.length)
        .withUnknown((record as? StepRecord.Started)?.unknownIn(run.runId))
}
