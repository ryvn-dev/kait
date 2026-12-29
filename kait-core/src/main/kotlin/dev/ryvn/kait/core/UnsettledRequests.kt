@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.currentCoroutineContext

/** An earlier request for a write that was started and has no recorded end: [step] of run [runId]. */
internal class UnsettledRequest(val runId: String, val step: StepKey)

/**
 * The open step because of which the write [step] of this turn is not sent: an earlier model step of this run, as [stored]
 * holds it, called [tool] with the same arguments or under [declaredKey], or another run that is not finished called it
 * under [declaredKey], which the tool's own key function made. A key that Kait made names one call, so nothing is looked for
 * by it. Null when there is no such step; one of another run is not found when the store cannot look for a key (KAIT-E245).
 * The step of a finished run is left out, since nobody can settle it any more, and so is one of a run whose own write makes
 * this call.
 */
internal suspend fun DurableRunState.unsettledRequest(
    stored: StoredRun,
    step: StepKey,
    tool: String,
    argumentsHash: String,
    declaredKey: String?,
): UnsettledRequest? {
    val modelStep = step.modelStep() ?: return null
    val before = stored.outcomeUnknown.firstOrNull { open ->
        open.intentText("tool") == tool && open.step.modelStep().let { it != null && it < modelStep } &&
            (open.intentText("argumentsHash") == argumentsHash || declaredKey != null && open.intentText("idempotencyKey") == declaredKey)
    }
    if (before != null) return UnsettledRequest(runId, before.step)
    val key = declaredKey?.takeUnless { '\u0000' in it } ?: return null
    val around = currentCoroutineContext()[EffectWatch]
    for (status in RunStatus.entries - RunStatus.Finished) {
        var last: String? = null
        while (true) {
            val runs = runsWith(key, status, last) ?: return null
            for (run in runs) {
                if (run.runId == runId || around?.isIn(run.runId) == true) continue
                store.loadRun(run.runId)?.openStep(tool, key)?.let { return UnsettledRequest(run.runId, it.step) }
            }
            last = runs.lastOrNull()?.runId ?: break
        }
    }
    return null
}

/** A page of the runs in [status] that hold a write under [key]; null when the store does not find runs by a key. */
private suspend fun DurableRunState.runsWith(key: String, status: RunStatus, after: String?): List<RunSnapshot>? = try {
    store.listRuns(RUNS_AT_ONCE, after, status, key)
} catch (e: KaitConfigurationException) {
    if (e.code != "KAIT-E245") throw e
    null
}

private fun StoredRun.openStep(tool: String, key: String): StepRecord.Started? =
    if (run.status == RunStatus.Finished) null else outcomeUnknown.firstOrNull { it.intentText("tool") == tool && it.intentText("idempotencyKey") == key }

private const val RUNS_AT_ONCE = 100

/** What the model reads for a write that was not sent because an earlier request for it has no known outcome. No run, step or key is in it. */
internal const val NOT_SENT_AGAIN: String =
    "Error: An earlier request for exactly this is still unsettled: it may have taken effect, or it may not. It was not sent " +
        "again. Tell the user that the earlier request is being checked. Do not say that it failed, and do not say that it was done."

/** Why a write was not sent over [earlier], for the application. */
internal fun notSentAgainReason(earlier: UnsettledRequest): String =
    "an earlier request for it is not settled: step '${earlier.step.id}' version ${earlier.step.version} of run " +
        "'${earlier.runId}' was started and has no recorded end. Ask the other system by that step's idempotency key and record " +
        "what it says with reconcileCompleted or reconcileFailed; until then this write is not sent"
