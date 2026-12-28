@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * KAIT-E221 unless every call of the paused step still to decide has its tool declared as at the pause, and a call no
 * person was needed for is to a tool that still has an `onlyWhen`. A call that has a result, or whose step has a record in
 * [stored], is read back and needs no tool.
 */
internal fun requireSameTools(toolsByName: Map<String, Tool>, runId: String, checkpoint: TurnCheckpoint, stored: StoredRun) {
    if (checkpoint !is TurnCheckpoint.Tools) return
    for ((index, call) in checkpoint.calls.withIndex()) {
        if (index in checkpoint.results || stored.toolRecord(turnStep(checkpoint.progress.step, index)) != null) continue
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
        if (index in checkpoint.unasked && tool?.approval?.conditional != true) {
            throw changedSetup(
                runId,
                "its call '${call.id}' was one the onlyWhen of tool '${call.name}' needed no person for, and this agent " +
                    "declares the tool without onlyWhen, so that every call needs one",
            )
        }
    }
}

/**
 * CheckpointException (KAIT-E106) with the turn's answer when turn [runId] stopped where a resume cannot tell what
 * already happened: while its afterAgent hooks ran, or while a last-writer-wins [checkpointer] saved its conversation and
 * the conversation does not hold exactly the messages of that save. Running either again could repeat a hook's effect or
 * replace what another run saved since, so a person decides. Returns the checkpoint, as saved when that save is read back.
 */
internal suspend fun requireFinishable(checkpointer: Checkpointer?, runId: String, checkpoint: TurnCheckpoint): TurnCheckpoint {
    if (checkpoint !is TurnCheckpoint.Committing) return checkpoint
    val progress = checkpoint.progress
    val conversationId = progress.conversationId
    val stopped = when {
        checkpoint.cleanup ->
            "its history for conversation '$conversationId' was saved and its afterAgent hooks were running, so they may have run in part"
        progress.conversationMode == COMPARE_AND_SET -> return checkpoint
        checkpointer != null && conversationId != null && historyMode(checkpointer) == progress.conversationMode &&
            progress.isSavedAs(checkpointer.load(conversationId)) -> return checkpoint.asSaved()
        else ->
            "its history for conversation '$conversationId' was being saved by a last-writer-wins checkpointer, so it may have been saved"
    }
    throw CheckpointException(
        checkpoint.result(runId),
        "Turn '$runId' was answered, but it stopped after that: $stopped. Resuming runs neither again. The answer is in " +
            "exception.result; check the conversation and the hooks' effects and, once they are right, then end the run with finishRun(\"$runId\").",
        uncertain = !checkpoint.cleanup,
    )
}

/**
 * KAIT-E126 while a write of a model step before the one [checkpoint] is at was started and has no recorded end: the turn
 * went on after it and cannot end over it, so nothing is recorded and no model or tool is asked before it is reconciled.
 */
internal suspend fun requireEarlierStepsEnded(store: ExecutionStore, checkpoint: TurnCheckpoint, stored: StoredRun) {
    val at = (checkpoint as? TurnCheckpoint.Tools)?.progress?.step
    val open = stored.outcomeUnknown.firstOrNull { record -> record.step.modelStep().let { it != null && it != at } } ?: return
    throw startedConflict(store, stored.run.runId, open)
}

/**
 * This checkpoint with what [stored] says now of each write that the model was told is unknown: a write reconciled since
 * is read as it was recorded.
 */
internal fun TurnCheckpoint.withRecordedEnds(stored: StoredRun): TurnCheckpoint = when (this) {
    is TurnCheckpoint.Tools -> withProgress(progress.withRecordedEnds(stored, lastAnswer = progress.step))
    is TurnCheckpoint.Model -> TurnCheckpoint.Model(progress.withRecordedEnds(stored, lastAnswer = progress.step - 1), prefix)
    is TurnCheckpoint.Started, is TurnCheckpoint.Committing -> this
}

/** This call, when its turn kept its outcome as unknown, as [stored] says now that it ended. */
private fun SettledCall.withRecordedEnd(stored: StoredRun): SettledCall {
    if (!writes || outcome != ToolCallOutcome.Unknown) return this
    return when (val record = stored.toolRecord(turnStep(at.step, at.index))) {
        is StepRecord.Completed -> endedAs(ToolCallOutcome.Completed, record.toolEnd(callId))
        is StepRecord.Failed -> record.toolEnd(callId).let { endedAs(it?.result?.outcome ?: ToolCallOutcome.Failed, it) }
        is StepRecord.Started, null -> this
    }
}

/** [withRecordedEnds] of a turn whose model answered last in model step [lastAnswer], once in each step. */
private fun TurnProgress.withRecordedEnds(stored: StoredRun, lastAnswer: Int): TurnProgress {
    var step = lastAnswer - messages.count { it is Message.Assistant }
    var calls = emptyList<ToolCall>()
    var outputs = emptyList<Message.ToolOutput>()
    return withEnds(
        messages.mapIndexed { at, message ->
            if (message is Message.Assistant) {
                step++
                calls = message.toolCalls
                outputs = messages.subList(at + 1, messages.size).asSequence().takeWhile { it !is Message.Assistant }
                    .filterIsInstance<Message.ToolOutput>().toList()
            }
            if (message is Message.ToolOutput && message.isError) message.withRecordedEnd(stored, step, calls, outputs) else message
        },
        settled.map { it.withRecordedEnd(stored) },
    )
}

/**
 * This error result of one of the [calls] of model step [step] as the write's record says it ended, when the model was
 * told that its outcome is unknown: the text says so, or the end was recorded after the turn last saved. The record is
 * that of the call with this result's id, by its place among the [outputs] of the step when several calls share the id, or
 * one the text names by its idempotency key, as 0.3 and earlier wrote it; a completed one counts before a failed one.
 */
private fun Message.ToolOutput.withRecordedEnd(
    stored: StoredRun,
    step: Int,
    calls: List<ToolCall>,
    outputs: List<Message.ToolOutput>,
): Message.ToolOutput {
    val asked = calls.indices.filter { calls[it].id == toolCallId }
    val answers = outputs.filter { it.toolCallId == toolCallId }
    val index = if (asked.size == answers.size) asked.getOrNull(answers.indexOfFirst { it === this }) else asked.singleOrNull()
    val own = index?.let { stored.startedToolRecord(turnStep(step, it)) }?.takeIf { calls[index].name == toolName && stored.startedBy(calls[index], it) }
    val named = stored.steps.filter { record ->
        record.intentText("tool").let { it != null && it == toolName } &&
            record.intentText("idempotencyKey")?.let { "$UNKNOWN_FOR'$it'" in text } == true
    }
    val saysUnknown = toldUnknown in text || UNKNOWN_FOR in text
    val ends = if (own != null && (saysUnknown || stored.endedSinceSaved(own))) named + own else named
    val completed = ends.filterIsInstance<StepRecord.Completed>().lastOrNull()
    val failed = ends.filterIsInstance<StepRecord.Failed>().lastOrNull()
    val end = when {
        completed != null -> recordedResult(toolCallId, completed.result, completed = true)
        failed != null -> recordedResult(toolCallId, failed.error, completed = false)
        else -> return this
    }
    return withText(end.text).withParts(end.content.parts).withIsError(end.isError)
}

/** What a model reads of a write of unknown outcome. A turn stored with these words is read by later versions, so a change keeps them here. */
private val toldUnknown: String = UnknownToolOutcomeException("", "").forTheModel

/** How 0.3 and earlier told a model of a write of unknown outcome, with the key; turns they stored are still resumed. */
private const val UNKNOWN_FOR = "outcome is unknown for intent "

/** True when [record] is of a write started for [call], whose arguments an approver may have changed. */
private fun StoredRun.startedBy(call: ToolCall, record: StepRecord): Boolean {
    val asked = approvals.lastOrNull { it.binding.step == record.step }?.binding?.argumentsHash
    return record.intentText("tool") == call.name &&
        (asked ?: record.intentText("argumentsHash")) == canonicalArgumentsHash(call.arguments)
}

/** True when nothing but steps' ends was recorded in this run since [record], so a turn that went on never read it. */
private fun StoredRun.endedSinceSaved(record: StepRecord): Boolean {
    val ends = steps.filter { it !is StepRecord.Started }.mapTo(HashSet()) { it.runVersion }
    return (record.runVersion..run.version).all { it in ends }
}

internal fun StepRecord.intentText(key: String): String? =
    ((intent as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * KAIT-E221 unless this agent saves the stopped turn's conversation as the agent that ran it did, and, under
 * compare-and-set, ConversationVersionConflictException (KAIT-E124) when the conversation moved on since the turn
 * loaded it: the turn could not save its history, so nothing is recorded and no model or tool is asked. A turn that
 * stopped while it saved its history is read back first: when the conversation holds exactly the messages of that save,
 * it landed, and the returned [checkpoint] is saved.
 */
internal suspend fun requireSameHistory(checkpointer: Checkpointer?, runId: String, checkpoint: TurnCheckpoint): TurnCheckpoint {
    val progress = (checkpoint as? TurnCheckpoint.Progressed)?.progress ?: return checkpoint
    val conversationId = progress.conversationId ?: return checkpoint
    val mode = historyMode(checkpointer)
    if (mode != progress.conversationMode) {
        throw changedSetup(
            runId,
            "its conversation '$conversationId' was loaded with a ${progress.conversationMode ?: "missing"} " +
                "checkpointer, and this agent's checkpointer is ${mode ?: "missing"}",
        )
    }
    val versioned = (checkpointer?.versioning as? CheckpointVersioning.CompareAndSet)?.store ?: return checkpoint
    val expected = progress.conversationVersion
        ?: throw changedSetup(runId, "its conversation '$conversationId' was kept without the version a compare-and-set checkpointer needs")
    val stored = versioned.load(conversationId)
    if (stored.version == expected) return checkpoint
    if (checkpoint is TurnCheckpoint.Committing && progress.isSavedAs(stored.messages)) return checkpoint.asSaved()
    throw ConversationVersionConflictException(conversationId, expected, stored.version)
}

/** True when [stored], a conversation as read back, holds exactly the messages of this progress. */
private fun TurnProgress.isSavedAs(stored: List<Message>): Boolean =
    TurnProgress.encodeMessages(stored) == TurnProgress.encodeMessages(messages)

/** Which parts of this binding differ in [called], by name and never by value. */
internal fun ApprovalBinding.differencesFrom(called: ApprovalBinding): List<String> = listOfNotNull(
    "tool".takeIf { toolName != called.toolName },
    "arguments".takeIf { argumentsHash != called.argumentsHash },
    "principal".takeIf { principal != called.principal },
    "tenant".takeIf { tenant != called.tenant },
    "domain version".takeIf { domainVersion != called.domainVersion },
)

/** ExecutionConflictException `ApprovalBindingMismatch`, whose suppressed exception names the [differences]. */
internal fun bindingMismatch(runId: String, step: StepKey, approvalId: String?, differences: List<String>): ExecutionConflictException =
    ExecutionConflictException(runId, ExecutionConflictReason.ApprovalBindingMismatch, step = step, approvalId = approvalId).apply {
        addSuppressed(IllegalStateException("What differs from the recorded call: ${differences.joinToString()}."))
    }

/**
 * ExecutionConflictException `ApprovalBindingMismatch` unless every call of the paused step that needs a person and has
 * not started derives, now, the binding settled at the pause: the step is refused before any decision is recorded or
 * write runs. A call that has a record is not asked about: what it did is read from the record. Once a write of the step
 * started, the domain version may have moved because of it and is not compared; such a call is refused on its own.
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
        if (index in checkpoint.results || stored.toolRecord(settled.step) != null) continue
        val call = checkpoint.calls[index]
        val tool = toolsByName[call.name] ?: continue
        val now = bindingOf(runId, tool, call, context, checkpoint.progress.step, index) ?: continue
        val expected = if (stored.wroteIn(settled.step)) settled.withDomainVersion(now.domainVersion) else settled
        if (now != expected) {
            throw bindingMismatch(
                runId, settled.step, stored.approvals.lastOrNull { it.binding.step == settled.step }?.approvalId,
                expected.differencesFrom(now),
            )
        }
    }
}
