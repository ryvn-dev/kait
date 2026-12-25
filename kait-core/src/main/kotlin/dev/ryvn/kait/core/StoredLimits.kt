@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitClaim
import dev.ryvn.kait.LimitTotal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The field `limits` of a step's intent, by which its start holds what the call counts: these claims, or null for none. The
 * maximum is null for each of the limits, named in [lifted], that a person let the call go over.
 */
internal fun List<LimitClaim>.asIntent(lifted: Set<String> = emptySet()): JsonArray? = takeIf { it.isNotEmpty() }?.let { claims ->
    buildJsonArray {
        for (claim in claims) {
            add(
                buildJsonObject {
                    put("name", claim.name)
                    put("key", claim.key)
                    put("amount", claim.amount)
                    put("max", claim.max.takeUnless { claim.name in lifted })
                },
            )
        }
    }
}

/** Whether [claim] goes over its limit when it is added to [total], of which [earlier] calls are about to take more. */
internal fun goesOver(claim: LimitClaim, total: LimitTotal, earlier: Long = 0): Boolean =
    claim.amount > claim.max - total.used - total.held - earlier

/** The [limits], by name, that a call goes over, and the [reason] the person reads who decides whether it may. */
internal class OverLimit(val limits: Set<String>, val reason: String)

/**
 * What the calls of one reply leave of the totals [read] gives, each call after the ones before it. In [over], by the call's
 * index, are the calls that go over a limit and wait for a person.
 */
internal class LimitRoom(private val read: suspend (String) -> LimitTotal) {
    private val totals = mutableMapOf<String, LimitTotal>()
    private val taken = mutableMapOf<String, Long>()

    val over: Map<Int, OverLimit> get() = asked
    private val asked = sortedMapOf<Int, OverLimit>()

    /**
     * Counts call [index], which counts [claims]; true when it goes over a limit and a person is asked about it, because its
     * tool [canAsk] one. Such a call takes its place all the same, since the person may let it through; one that nobody is
     * asked about will be refused, and takes none.
     */
    suspend fun goesOver(index: Int, claims: List<LimitClaim>, canAsk: Boolean): Boolean {
        val limits = claims.filter { goesOver(it, total(it.key), taken[it.key] ?: 0) }
        if (limits.isNotEmpty()) {
            if (!canAsk) return false
            val reasons = limits.map { overLimitReason(it, total(it.key), taken[it.key] ?: 0) }
            asked[index] = OverLimit(limits.map { it.name }.toSet(), reasons.joinToString(" "))
        }
        for (claim in claims) taken[claim.key] = ((taken[claim.key] ?: 0) + claim.amount).coerceAtMost(LARGEST_TOTAL)
        return limits.isNotEmpty()
    }

    private suspend fun total(key: String): LimitTotal = totals[key] ?: read(key).also { totals[key] = it }
}

/** What a person reads who decides about a call that goes over [claim], of which [total] and [earlier] calls take a part. */
private fun overLimitReason(claim: LimitClaim, total: LimitTotal, earlier: Long): String {
    val before = (total.used + total.held + earlier).coerceAtMost(LARGEST_TOTAL)
    return "This call goes over a limit over every run: it counts ${claim.amount}, earlier calls took $before, and the limit is " +
        "${claim.max}." + reasonText(claim.because) + " Approving the call lets it go over."
}

/**
 * What the model reads for a call that was refused because of [claim]: what happened, and then the limit's own reason. The
 * total's key and what others counted stay out of it.
 */
internal fun limitReachedText(claim: LimitClaim): String = "Error: tool call denied: ${limitReachedReason(claim)}"

internal fun limitReachedReason(claim: LimitClaim): String =
    "the call did not run and nothing was done. It counts ${claim.amount} toward a limit of ${claim.max} over every run, and less " +
        "than ${claim.amount} of the limit is left. Tell the user that it was not done. Do not call again with a smaller amount or " +
        "with several smaller ones: every call counts toward the same limit." + reasonText(claim.because)

/** KAIT-E248: tool [toolName] has a limit over every run and [path] has no step to count it in, so it did not run. */
internal fun limitNeedsStepError(toolName: String, path: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E248",
        "Tool '$toolName' has a limit over every run (declared with limitTotal), and $path has no step to count it in, so it " +
            "did not run. Run the turn with agent.start(message, context, runId, conversationId, owner) and continue it with " +
            "agent.resume; in a run scope, call the tool with callAfterApproval.",
    )
