@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/**
 * The calls of a turn that count before a call of the step [at] is at, for an approval rule over the whole turn. They are
 * read from what the turn stored and nothing else, so another process counts the same: the steps and approvals of
 * [stored], and the messages and calls of [at]. [now] is the store's time, and [refused] are calls of the step the tool's
 * own check refused that have no result yet.
 */
internal class EarlierCalls(
    private val stored: StoredRun,
    private val at: TurnCheckpoint.Tools,
    private val now: Instant,
    private val refused: Set<Int> = emptySet(),
) {
    /**
     * The arguments of each earlier call to the tool of call [index] that took effect, may have, or still can, oldest
     * first, each as it runs, an approver's changes included. Null when one that counts cannot be told: its arguments
     * are in no message that is left, or its step does not say whose call it was.
     */
    fun before(index: Int): List<JsonObject>? {
        val tool = at.calls[index].name
        val ran = stored.steps
            .filter { it !is StepRecord.Failed && !it.isReadCall && (it.step.modelStep() ?: at.progress.step) < at.progress.step }
            .sortedWith(compareBy({ it.step.modelStep() }, { it.step.id.substringAfterLast(':').toIntOrNull() }))
        val counted = ArrayList<JsonObject>()
        for (record in ran) {
            val called = record.intentText("tool") ?: return null
            if (called == tool) counted += argumentsOf(record) ?: return null
        }
        for (earlier in 0 until index) {
            val call = at.calls[earlier]
            if (call.name != tool || call.argumentsError != null) continue
            when (val record = stored.toolRecord(turnStep(at.progress.step, earlier))) {
                is StepRecord.Failed -> Unit
                null -> counted += reserved(earlier) ?: continue
                else -> counted += argumentsOf(record) ?: return null
            }
        }
        return counted
    }

    /** The arguments call [index] of the step will run with; null when it has its result or can no longer run. */
    private fun reserved(index: Int): JsonObject? {
        if (index in at.results || index in refused) return null
        val approval = stored.approvals.lastOrNull { it.binding.step == turnStep(at.progress.step, index) }
            ?: return at.calls[index].arguments
        val over = approval.state == ApprovalState.Denied || approval.state == ApprovalState.Expired || !now.isBefore(approval.expiresAt)
        return if (over) null else approval.editedArguments ?: at.calls[index].arguments
    }

    /** The arguments of the call [record] is of, by the hash its start recorded: equal hashes are equal arguments. */
    private fun argumentsOf(record: StepRecord): JsonObject? {
        val hash = record.intentText("argumentsHash") ?: return null
        val tool = record.intentText("tool")
        val asked = (at.progress.messages.asSequence().filterIsInstance<Message.Assistant>().flatMap { it.toolCalls } + at.calls)
            .filter { it.name == tool }.map { it.arguments }
        val edited = stored.approvals.asSequence().filter { it.binding.toolName == tool }.mapNotNull { it.editedArguments }
        return (asked + edited).firstOrNull { canonicalArgumentsHash(it) == hash }
    }
}

/**
 * What the person who decides call [index] of the step [at] is at reads as its reason: what the `because` of its [tool]
 * says of it after the turn's [earlier] calls, and that it goes over a limit of the tool; null when neither says anything.
 * When the earlier calls are not known, or the function throws or answers blank, a sentence that says so, never silence.
 */
internal fun approvalReason(
    runId: String,
    tool: Tool?,
    at: TurnCheckpoint.Tools,
    index: Int,
    earlier: List<JsonObject>?,
    reasonOf: (Tool) -> ((JsonObject, List<JsonObject>) -> String)?,
): String? = listOfNotNull(ruleReason(runId, tool, at, index, earlier, reasonOf), at.overLimit[index]?.reason).takeIf { it.isNotEmpty() }?.joinToString(" ")

private fun ruleReason(
    runId: String,
    tool: Tool?,
    at: TurnCheckpoint.Tools,
    index: Int,
    earlier: List<JsonObject>?,
    reasonOf: (Tool) -> ((JsonObject, List<JsonObject>) -> String)?,
): String? {
    val because = tool?.let(reasonOf) ?: return null
    if (earlier == null) return UNCOUNTED_REASON
    return try {
        because(at.calls[index].arguments, earlier).takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        logReasonFailure(runId, tool.name, e)
        null
    } ?: MISSING_REASON
}

/** What an approver reads when the turn's history no longer says what an earlier call of the tool was. */
internal const val UNCOUNTED_REASON: String =
    "This tool's rule counts its earlier calls in this turn, and the arguments of at least one are no longer in the " +
        "turn's history, so the total is not known. Check what the turn did before you decide."

/** What an approver reads when the tool's `because` said nothing. */
internal const val MISSING_REASON: String =
    "This tool's rule asks for a person, and its reason could not be told: its because failed or was blank. Check the " +
        "arguments and what the turn did before you decide."
