@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import java.time.Instant
import java.util.TreeSet

/** Experimental: a write that was started and has no recorded end, as [openWrites] lists it. */
@ExperimentalKaitApi
public class OpenWrite internal constructor(
    /** Run the write belongs to; `reconcileCompleted` and `reconcileFailed` take it with [step]. */
    public val runId: String,
    /** Step the write is recorded as; for a durable step or a recorded write its id is the name your code gave it. */
    public val step: StepKey,
    /** Name of the tool that writes; null for a durable step and for a recorded write. */
    public val toolName: String?,
    /** Whose turn made the write; null for a turn that was started without an owner and for a run that is no turn. */
    public val owner: TurnOwner?,
    /**
     * Why it is not known, since when, and the key to ask the other system by. The key of a durable step is
     * `<run id>:<step id>@<version>`, which the other system knows only if the step's block sent it.
     */
    public val unknown: WriteOutcome.Unknown,
) {
    override fun equals(other: Any?): Boolean = other is OpenWrite && runId == other.runId && step == other.step &&
        toolName == other.toolName && owner == other.owner && unknown == other.unknown

    override fun hashCode(): Int = listOf(runId, step, toolName, owner, unknown).hashCode()

    override fun toString(): String = "OpenWrite(runId=$runId, step=$step, toolName=$toolName, owner=$owner, unknown=$unknown)"
}

/**
 * Experimental: at most [limit] writes that were started and have no recorded end, over all runs of this store that are not
 * finished, the oldest first; pass the last one as [after] to get the next. They are the writes of turns, those that ran
 * after an approval, durable steps and recorded writes.
 *
 * [WriteOutcome.Unknown.why] is [UnknownWhy.StillRunning] while the worker that started the write may still be making it.
 * Any other one waits for an answer: ask the other system by its key, then record what it says with `reconcileCompleted` or
 * `reconcileFailed`, which take a `by` and a `note`. A durable step records no such time, so it is never `StillRunning`:
 * settle one only when its [WriteOutcome.Unknown.since] is longer ago than your longest step takes.
 *
 * Not in the list: a step that holds the turn of an agent, whose own run has its writes, and a step your code started with
 * [ExecutionStore.startStep] in a form of its own. Every call reads each run that is not finished, so call it from a job or
 * for an operator's page, not for each request.
 */
@ExperimentalKaitApi
public suspend fun ExecutionStore.openWrites(limit: Int = 100, after: OpenWrite? = null): List<OpenWrite> {
    require(limit > 0) { "limit must be positive; got $limit." }
    val oldest = TreeSet(oldestFirst)
    val now = now()
    var lastRun: String? = null
    while (true) {
        val runs = listResumableRuns(RUNS_AT_ONCE, lastRun)
        for (run in runs) {
            for (write in loadRun(run.runId)?.openWrites(now).orEmpty()) {
                if (after != null && oldestFirst.compare(write, after) <= 0) continue
                oldest += write
                if (oldest.size > limit) oldest.pollLast()
            }
        }
        lastRun = runs.lastOrNull()?.runId ?: return oldest.toList()
    }
}

private const val RUNS_AT_ONCE = 100

private val oldestFirst: Comparator<OpenWrite> =
    compareBy({ it.unknown.since }, { it.runId }, { it.step.id }, { it.step.version })

private fun StoredRun.openWrites(now: Instant): List<OpenWrite> = outcomeUnknown.mapNotNull { record ->
    when (record.kind) {
        StepKind.Tool, StepKind.Durable ->
            OpenWrite(run.runId, record.step, record.intentText("tool"), turnOwner(), record.unknownIn(run.runId, now))
        StepKind.Turn, StepKind.Read, null -> null
    }
}

/**
 * What is not known of the work this started step of run [runId] stands for. At [now], on the store's time, another worker
 * may still be at it until the lease its start recorded ends; without [now] nobody is taken to be.
 */
internal fun StepRecord.Started.unknownIn(runId: String, now: Instant? = null): WriteOutcome.Unknown {
    val leaseUntil = leaseEnd(this)
    val running = now != null && leaseUntil != null && now.isBefore(leaseUntil)
    return WriteOutcome.Unknown(
        intentText("idempotencyKey") ?: stepIntentId(runId, step),
        if (running) UnknownWhy.StillRunning else UnknownWhy.NoCheck,
        startedAt,
        leaseUntil,
    )
}
