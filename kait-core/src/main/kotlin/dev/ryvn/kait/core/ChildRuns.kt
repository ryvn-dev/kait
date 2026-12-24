@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.TurnOwner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** The prefix of every child run id; a run id with it is never started or resumed through the public calls. */
internal const val CHILD_RUN_PREFIX: String = "kait:child:"

/** The deepest a child may sit below its root run, which is at depth 0. */
internal const val MAX_CHILD_DEPTH: Int = 8

/** True when [runId] is in the form only the runtime gives a child run. */
internal fun isChildRunId(runId: String): Boolean = runId.startsWith(CHILD_RUN_PREFIX)

/**
 * The id of the child run that call [index] of model step [step] of run [parentId] delegates to: derived from that
 * call's place alone, so a resumed parent finds the same child, never from the provider's call id or the arguments.
 */
internal fun childRunId(parentId: String, step: Int, index: Int): String =
    CHILD_RUN_PREFIX + "v1:" + sha256Hex(parentId, step.toString(), index.toString())

/**
 * The id of the run that holds the turn of turn step [step] of run scope [parentId]: derived from the step's place, as
 * [childRunId] is from a call's, with one part more, so that the two never name one run.
 */
internal fun turnStepRunId(parentId: String, step: StepKey): String =
    CHILD_RUN_PREFIX + "v1:" + sha256Hex(parentId, "turnStep", step.id, step.version.toString())

/**
 * What the child of one call is bound to: the child agent's [name], the [message] it was given, its tools as declared
 * ([declarationOf], sorted by tool name) and the [owner] it acts for. A resume under any other binding is refused.
 */
internal fun childBinding(name: String, message: String, tools: Collection<Tool>, owner: TurnOwner?): String {
    val declarations = tools.sortedBy { it.name }.map { "${it.name}=${declarationOf(it)}" }
    return sha256Hex(
        name, message, declarations.size.toString(), *declarations.toTypedArray(),
        owner?.principal ?: "", owner?.tenant ?: "",
    )
}

/** Lowercase hex SHA-256 of [parts], each as its UTF-8 bytes after their length as 4 big-endian bytes. */
internal fun sha256Hex(vararg parts: String): String {
    val bytes = ByteArrayOutputStream()
    for (part in parts) {
        val utf8 = part.toByteArray(Charsets.UTF_8)
        bytes.write(utf8.size ushr 24)
        bytes.write(utf8.size ushr 16)
        bytes.write(utf8.size ushr 8)
        bytes.write(utf8.size)
        bytes.write(utf8)
    }
    return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * The child side of a delegation: call [index] of model step [step] of run [parentId] gave child agent [name] work
 * under [binding], at [depth] below the root. The child run keeps it, and its parent's link must name the same. The run of
 * a turn step names that step of run scope [parentId] in [scopeStep]; [step] and [index] are 0 then and say nothing.
 */
internal class ChildLink(
    val parentId: String,
    val step: Int,
    val index: Int,
    val name: String,
    val binding: String,
    val depth: Int,
    val scopeStep: StepKey? = null,
) {
    fun sameAs(other: ChildLink?): Boolean =
        other != null && other.parentId == parentId && other.step == step && other.index == index && other.name == name &&
            other.binding == binding && other.depth == depth && other.scopeStep == scopeStep
}

/**
 * The parent side of a delegation, kept in the parent's checkpoint of the step: the call at [index] delegates to child
 * agent [name] under [binding] in run [childId], [created] once the child run exists and [returned] once the call's
 * result is what the child returned, with the [aliases] its paused approvals are shown under (alias to the child's
 * approval id), and [charged], what of the child's provider attempts and tokens the parent already counted. The run's
 * record shows the call as one, under [ids], however many resumes it takes, and names the child by [recordId], the id
 * of the child's own record; null when the store keeps no records.
 */
internal class ParentLink(
    val index: Int,
    val name: String,
    val binding: String,
    val childId: String,
    val ids: CallIds,
    val created: Boolean = false,
    val recordId: String? = null,
    val returned: Boolean = false,
    val aliases: Map<String, String> = emptyMap(),
    val charged: ChildCharge = ChildCharge.NONE,
) {
    private fun with(
        created: Boolean = this.created,
        recordId: String? = this.recordId,
        returned: Boolean = this.returned,
        aliases: Map<String, String> = this.aliases,
        charged: ChildCharge = this.charged,
    ): ParentLink = ParentLink(index, name, binding, childId, ids, created, recordId, returned, aliases, charged)

    fun withCreated(recordId: String?): ParentLink = with(created = true, recordId = recordId)

    fun withReturned(): ParentLink = with(returned = true)

    fun withAliases(aliases: Map<String, String>): ParentLink = with(aliases = aliases)

    fun withCharged(charged: ChildCharge): ParentLink = with(charged = charged)
}

/** Provider attempts and tokens of a child run, as counted against its ancestors. */
internal class ChildCharge(val attempts: Int, val inputTokens: Long, val outputTokens: Long) {
    /** The higher of this and [other] in each count: what is counted once both were seen. */
    fun atLeast(other: ChildCharge): ChildCharge =
        ChildCharge(maxOf(attempts, other.attempts), maxOf(inputTokens, other.inputTokens), maxOf(outputTokens, other.outputTokens))

    /** What [now] adds to this, never less than nothing in any count. */
    fun upTo(now: ChildCharge): ChildCharge =
        ChildCharge(
            maxOf(0, now.attempts - attempts), maxOf(0, now.inputTokens - inputTokens), maxOf(0, now.outputTokens - outputTokens),
        )

    companion object {
        val NONE: ChildCharge = ChildCharge(0, 0, 0)
    }
}

/**
 * What a finished child run returned to its parent, kept in its finished state: [completed] with the answer [text],
 * or failed with [code] and the [text] the parent's model reads, with the child's own usage and provider attempts, and
 * the [writes] of it and of the runs below it that took effect or may have; null in a receipt written before it named
 * them, when they are read from the child's steps instead. [files] are the files its run names, read from the run and
 * never kept in the receipt.
 */
internal class ChildReceipt(
    val completed: Boolean,
    val text: String,
    val code: String?,
    val charge: ChildCharge,
    val writes: List<ChildWrite>? = null,
    val files: List<FileContentPart> = emptyList(),
)

/**
 * A write step [step] of child run [runId], a call of tool [tool], as its record says: Completed when it took effect,
 * Unknown when it was started and may have, Failed or Rejected when it did not. It never holds the call's arguments or
 * key.
 */
internal class ChildWrite(val runId: String, val tool: String, val step: String, val outcome: ToolCallOutcome) {
    val mayHaveTakenEffect: Boolean get() = outcome == ToolCallOutcome.Completed || outcome == ToolCallOutcome.Unknown
}

/**
 * The write steps of this run's tool calls, whatever they came to. A refused or denied call never started, so its step
 * has no intent and is none.
 */
private fun StoredRun.ownWrites(): List<ChildWrite> = steps.mapNotNull { record ->
    val tool = ((record.intent as? JsonObject)?.get("tool") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
    val outcome = when (record) {
        is StepRecord.Started -> ToolCallOutcome.Unknown
        is StepRecord.Completed -> ToolCallOutcome.Completed
        is StepRecord.Failed -> recordedResult(tool, record.error, completed = false).outcome
    }
    ChildWrite(run.runId, tool, record.step.id, outcome)
}

/**
 * The writes of turn [stored], then those of the child runs its model steps up to [lastStep] delegated to, at any
 * depth: a finished child's from its receipt, and any other's, or those of a receipt that does not name them, from its
 * steps. A turn whose agent has no child agents is read with [lastStep] -1, which loads no other run.
 */
internal suspend fun ExecutionStore.writesOf(stored: StoredRun, lastStep: Int): List<ChildWrite> {
    val writes = stored.ownWrites().toMutableList()
    for (step in 0..lastStep) {
        val below = loadRun(childRunId(stored.run.runId, step, 0)) ?: continue
        val finished = below.run.status == RunStatus.Finished
        val receipt = if (finished) TurnCheckpoint.finishedChild(below.run.runId, below.run.state)?.second else null
        writes += receipt?.writes ?: writesOf(below, if (finished) lastStep else TurnCheckpoint.stepOf(below.run.state))
    }
    return writes
}

/**
 * True when open turn [stored] can start work it has not started: a call of its step without a result or a record, or,
 * while it asks its model, any call as long as no write of it or below it was started. A call handed to a child run has
 * what that run has. State that cannot be read has none: whoever resumes the turn reports it.
 */
internal suspend fun ExecutionStore.hasUnstartedWork(stored: StoredRun): Boolean {
    if (stored.run.status == RunStatus.Finished) return false
    val checkpoint = try {
        TurnCheckpoint.decode(stored.run.runId, stored.run.state)
    } catch (unreadable: KaitConfigurationException) {
        return false
    }
    return when (checkpoint) {
        is TurnCheckpoint.Started -> true
        is TurnCheckpoint.Model -> writesOf(stored, checkpoint.progress.step).isEmpty()
        is TurnCheckpoint.Committing -> false
        is TurnCheckpoint.Tools -> checkpoint.calls.indices.any { index ->
            when {
                index in checkpoint.results || stored.hasRecord(turnStep(checkpoint.progress.step, index)) -> false
                checkpoint.link?.index == index -> loadRun(checkpoint.link.childId)?.let { hasUnstartedWork(it) } ?: true
                else -> true
            }
        }
    }
}

/** Where a turn sits: [leased] runs only under a run lease, and [child] is its link when it is a child run. */
internal class TurnLineage(val leased: Boolean, val child: ChildLink?) {
    companion object {
        val PLAIN: TurnLineage = TurnLineage(false, null)
    }
}
