@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool

/** KAIT-E221 unless every call of the paused step still without a result has its tool declared as at the pause. */
internal fun requireSameTools(toolsByName: Map<String, Tool>, runId: String, checkpoint: TurnCheckpoint) {
    if (checkpoint !is TurnCheckpoint.Tools) return
    for ((index, call) in checkpoint.calls.withIndex()) {
        if (index in checkpoint.results) continue
        val tool = toolsByName[call.name]
        if (declarationOf(tool) != checkpoint.declarations.getOrNull(index)) {
            throw changedSetup(
                runId,
                if (tool == null) {
                    "its call '${call.id}' is to tool '${call.name}', which this agent does not have"
                } else {
                    "its call '${call.id}' is to tool '${call.name}', which this agent declares otherwise (its " +
                        "schema, whether it writes, or whether it needs a person's approval)"
                },
            )
        }
    }
}

/**
 * KAIT-E221 unless this agent saves the paused turn's conversation as the agent that paused it did, and, under
 * compare-and-set, ConversationVersionConflictException (KAIT-E124) when the conversation moved on since the turn
 * loaded it: the turn could not save its history, so nothing is recorded and no tool runs.
 */
internal suspend fun requireSameHistory(checkpointer: Checkpointer?, runId: String, checkpoint: TurnCheckpoint) {
    val conversationId = (checkpoint as? TurnCheckpoint.Tools)?.conversationId ?: return
    val mode = historyMode(checkpointer)
    if (mode != checkpoint.conversationMode) {
        throw changedSetup(
            runId,
            "its conversation '$conversationId' was loaded with a ${checkpoint.conversationMode ?: "missing"} " +
                "checkpointer, and this agent's checkpointer is ${mode ?: "missing"}",
        )
    }
    val versioned = (checkpointer?.versioning as? CheckpointVersioning.CompareAndSet)?.store ?: return
    val expected = checkpoint.conversationVersion
        ?: throw changedSetup(runId, "its conversation '$conversationId' was kept without the version a compare-and-set checkpointer needs")
    val actual = versioned.load(conversationId).version
    if (actual != expected) throw ConversationVersionConflictException(conversationId, expected, actual)
}

/**
 * ExecutionConflictException `ApprovalBindingMismatch` unless every call of the paused step that needs a person
 * derives, now, the binding settled at the pause: the step is refused before any decision is recorded or write runs.
 */
internal suspend fun <C> requireSettledBindings(
    toolsByName: Map<String, Tool>,
    runId: String,
    checkpoint: TurnCheckpoint,
    context: C,
    stored: StoredRun,
) {
    if (checkpoint !is TurnCheckpoint.Tools) return
    for ((index, settled) in checkpoint.bindings) {
        if (index in checkpoint.results) continue
        val call = checkpoint.calls[index]
        val tool = toolsByName[call.name] ?: continue
        val now = bindingOf(runId, tool, call, context, checkpoint.step, index) ?: continue
        if (now != settled) {
            throw ExecutionConflictException(
                runId, ExecutionConflictReason.ApprovalBindingMismatch, step = settled.step,
                approvalId = stored.approvals.lastOrNull { it.binding.step == settled.step }?.approvalId,
            )
        }
    }
}
