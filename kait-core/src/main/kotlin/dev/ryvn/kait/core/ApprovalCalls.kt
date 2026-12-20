@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Runtime side of callAfterApproval; [gated] calls its hook after the gate allowed the call, and a non-null hook result replaces the run. */
internal class ApprovalCalls(
    private val clock: Clock,
    private val gated: suspend (ToolCall, suspend (ToolCallRequest) -> ToolResult?) -> ToolResult,
) {
    private sealed interface Decision {
        class Settled(val result: ToolResult) : Decision
        class Wait(val approval: ApprovalRecord) : Decision
        object Run : Decision
    }

    suspend fun call(
        durable: DurableRunState?,
        id: String,
        version: Int,
        name: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: Instant,
    ): ApprovalCall {
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "callAfterApproval '$id' needs an execution store, but this run scope has none, so no approval could be " +
                "recorded. Open the scope with runScope(executionStore, runId, context) using a stable run id.",
        )
        val step = StepKey(id, version)
        val callId = "${state.runId}:$id@$version"
        val binding = ApprovalBinding(
            state.runId, step, name, canonicalArgumentsHash(arguments), principal, tenant, domainVersion,
        )
        state.mutex.withLock {
            state.loadOrCreate().stepRecord(step)?.let { return ApprovalCall.Done(replay(state.runId, it, callId)) }
        }
        var decision: Decision? = null
        val result = gated(ToolCall(callId, name, arguments)) { request ->
            val decided = state.mutex.withLock { decide(state, step, callId, binding, request, expiresAt) }
            decision = decided
            when (decided) {
                is Decision.Settled -> decided.result
                is Decision.Wait -> ToolResult(callId, "Waiting for approval '${decided.approval.approvalId}'.", isError = true)
                Decision.Run -> null
            }
        }
        when (val decided = decision) {
            is Decision.Wait -> return ApprovalCall.Waiting(decided.approval)
            Decision.Run -> state.mutex.withLock { record(state, step, result) }
            else -> Unit
        }
        return ApprovalCall.Done(result)
    }

    private suspend fun decide(
        state: DurableRunState,
        step: StepKey,
        callId: String,
        binding: ApprovalBinding,
        request: ToolCallRequest,
        expiresAt: Instant,
    ): Decision {
        val stored = state.loadOrCreate()
        stored.stepRecord(step)?.let { return Decision.Settled(replay(state.runId, it, callId)) }
        val approvalId = approvalIdOf(stored, step)
        val approval = approvalId?.let(stored::approvalRecord)
        val now = clock.instant()
        return when {
            approval != null && approval.state == ApprovalState.Denied -> deny(state, stored, step, callId, approval)
            approval != null && approval.permits(binding, now) -> {
                // Starting the step from the version the approval was checked at is the one write that uses the
                // approval: of two processes that both found it valid, only one start succeeds.
                state.version = state.store.startStep(
                    state.runId, step,
                    buildJsonObject {
                        put("v", 1)
                        put("tool", binding.toolName)
                        put("argumentsHash", binding.argumentsHash)
                        put("approvalId", approval.approvalId)
                        put("idempotencyKey", request.idempotencyKey)
                    },
                    state.version,
                )
                running(state, stored)
                Decision.Run
            }
            approval != null && approval.state == ApprovalState.Pending && approval.binding == binding &&
                now.isBefore(approval.expiresAt) -> Decision.Wait(approval)
            else -> {
                if (approval != null && approval.binding == binding && !now.isBefore(approval.expiresAt) &&
                    !now.isBefore(expiresAt)
                ) {
                    throw ExecutionConflictException(
                        state.runId, ExecutionConflictReason.ApprovalExpired, step = step, approvalId = approval.approvalId,
                    )
                }
                require(now.isBefore(expiresAt)) {
                    "callAfterApproval '${step.id}' got expiresAt $expiresAt, which is not after the agent clock's " +
                        "time $now, so no approval was requested. Pass the instant until which the data the approver " +
                        "sees stays valid, and refresh that data (a new quote and domainVersion) once it has passed."
                }
                val requested = if (approvalId != null && approval == null) {
                    approvalId
                } else {
                    UUID.randomUUID().toString().also { fresh ->
                        state.version = state.store.saveRun(
                            state.runId, RunStatus.Waiting, withApproval(stored, step, fresh), state.version,
                        )
                    }
                }
                state.version = state.store.requestApproval(binding.runId, requested, binding, expiresAt, state.version)
                Decision.Wait(ApprovalRecord(requested, binding, expiresAt, ApprovalState.Pending, null, null))
            }
        }
    }

    private suspend fun deny(
        state: DurableRunState,
        stored: StoredRun,
        step: StepKey,
        callId: String,
        approval: ApprovalRecord,
    ): Decision {
        running(state, stored)
        val text = "Error: tool call denied: approval '${approval.approvalId}' was denied by ${approval.decidedBy}"
        state.version = state.store.failStep(state.runId, step, outcomeOf(ToolCallOutcome.Rejected, text), state.version)
        return Decision.Settled(ToolResult(callId, text, isError = true).withOutcome(ToolCallOutcome.Rejected))
    }

    private suspend fun running(state: DurableRunState, stored: StoredRun) {
        if (stored.run.status != RunStatus.Running) {
            state.version = state.store.saveRun(state.runId, RunStatus.Running, stored.run.state, state.version)
        }
    }

    private suspend fun record(state: DurableRunState, step: StepKey, result: ToolResult) {
        val payload = outcomeOf(result.outcome, result.text)
        state.version = when (result.outcome) {
            ToolCallOutcome.Completed -> state.store.completeStep(state.runId, step, payload, state.version)
            ToolCallOutcome.Failed, ToolCallOutcome.Rejected ->
                state.store.failStep(state.runId, step, payload, state.version)
            ToolCallOutcome.Unknown, ToolCallOutcome.Cancelled -> return
        }
    }

    private fun replay(runId: String, record: StepRecord, callId: String): ToolResult {
        val (payload, recordedAs) = when (record) {
            is StepRecord.Started -> throw ExecutionConflictException(
                runId, ExecutionConflictReason.StepOutcomeUnknown, step = record.step,
            )
            is StepRecord.Completed -> record.result to ToolCallOutcome.Completed
            is StepRecord.Failed -> record.error to ToolCallOutcome.Failed
        }
        val fields = (payload as? JsonObject)?.takeIf { it["v"]?.jsonPrimitive?.intOrNull == 1 }
        val outcome = fields?.get("outcome")?.jsonPrimitive?.content
            ?.let { recorded -> ToolCallOutcome.entries.firstOrNull { it.name.lowercase() == recorded } }
            ?: recordedAs
        val text = fields?.get("text")?.jsonPrimitive?.contentOrNull
            ?: (payload as? JsonPrimitive)?.contentOrNull
            ?: payload.toString()
        return ToolResult(callId, text, isError = outcome != ToolCallOutcome.Completed).withOutcome(outcome)
    }

    private fun outcomeOf(outcome: ToolCallOutcome, text: String): JsonObject = buildJsonObject {
        put("v", 1)
        put("outcome", outcome.name.lowercase())
        put("text", text)
    }

    private fun approvalIdOf(stored: StoredRun, step: StepKey): String? =
        approvalsOf(stored).firstOrNull { it.matches(step) }?.get("approvalId")?.jsonPrimitive?.content

    private fun withApproval(stored: StoredRun, step: StepKey, approvalId: String): JsonElement = buildJsonObject {
        put("v", 1)
        put(
            "approvals",
            buildJsonArray {
                approvalsOf(stored).filterNot { it.matches(step) }.forEach { add(it) }
                add(
                    buildJsonObject {
                        put("step", step.id)
                        put("version", step.version)
                        put("approvalId", approvalId)
                    },
                )
            },
        )
    }

    private fun approvalsOf(stored: StoredRun): List<JsonObject> {
        val state = stored.run.state as? JsonObject ?: return emptyList()
        val format = state["v"]?.jsonPrimitive?.intOrNull
        if (format == null && state.isEmpty()) return emptyList()
        check(format == 1) {
            "Run '${stored.run.runId}' has state in format $format, which this Kait version cannot read; it was not " +
                "changed. Resume it with the Kait version that wrote it."
        }
        return (state["approvals"] as? JsonArray).orEmpty().map { it.jsonObject }
    }

    private fun JsonObject.matches(step: StepKey): Boolean =
        get("step")?.jsonPrimitive?.content == step.id && get("version")?.jsonPrimitive?.int == step.version
}
