package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext


/** Per-million-token prices used to convert [Usage] to cost; a negative price throws IllegalArgumentException. A plain class: changed copies come from the `with` functions. */
public class TokenPricing(
    /** Price per million input tokens, in the caller-chosen currency unit. */
    public val inputPerMillionTokens: Double,
    /** Price per million output tokens, in the caller-chosen currency unit. */
    public val outputPerMillionTokens: Double,
) {
    init {
        require(inputPerMillionTokens >= 0.0 && outputPerMillionTokens >= 0.0) {
            "TokenPricing prices must be zero or positive amounts per million tokens."
        }
    }

    /** Cost of [usage] at these prices, in the same currency unit. */
    public fun cost(usage: Usage): Double =
        (usage.inputTokens * inputPerMillionTokens + usage.outputTokens * outputPerMillionTokens) / 1_000_000

    /** Returns a copy with [inputPerMillionTokens] replaced. */
    public fun withInputPerMillionTokens(inputPerMillionTokens: Double): TokenPricing =
        TokenPricing(inputPerMillionTokens, outputPerMillionTokens)

    /** Returns a copy with [outputPerMillionTokens] replaced. */
    public fun withOutputPerMillionTokens(outputPerMillionTokens: Double): TokenPricing =
        TokenPricing(inputPerMillionTokens, outputPerMillionTokens)

    override fun equals(other: Any?): Boolean =
        other is TokenPricing &&
            inputPerMillionTokens == other.inputPerMillionTokens &&
            outputPerMillionTokens == other.outputPerMillionTokens

    override fun hashCode(): Int = listOf(inputPerMillionTokens, outputPerMillionTokens).hashCode()

    override fun toString(): String =
        "TokenPricing(inputPerMillionTokens=$inputPerMillionTokens, outputPerMillionTokens=$outputPerMillionTokens)"
}

/** Thrown when a token or cost budget ceiling is reached (KAIT-E111). */
public class BudgetExceededException internal constructor(
    /** Token usage recorded for the run or call. */
    public val usage: Usage,
    /** Recorded cost, or null when no pricing applied. */
    public val cost: Double?,
    /** Token ceiling that was reached, or null when only a cost ceiling applied. */
    public val maxTokens: Int?,
    /** Cost ceiling that was reached, or null when only a token ceiling applied. */
    public val maxCost: Double?,
    internal val scoped: Boolean,
) : KaitException(
    budgetMessage(usage, maxTokens, cost, maxCost, scoped),
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E111",
) {
    /**
     * Budget failure for a custom budget check; the message names the limit reached and tells the reader to raise it
     * in `budgetMiddleware`, as the built-in per-run check does (a [withBudget] scope says `withBudget` instead).
     */
    public constructor(
        usage: Usage,
        cost: Double?,
        maxTokens: Int?,
        maxCost: Double?,
    ) : this(usage, cost, maxTokens, maxCost, scoped = false)
}

private fun budgetMessage(usage: Usage, maxTokens: Int?, cost: Double?, maxCost: Double?, scoped: Boolean = false): String {
    val where = if (scoped) "withBudget" else "budgetMiddleware"
    val reached = mutableListOf<String>()
    val parameters = mutableListOf<String>()
    if (maxTokens != null && usage.totalTokens >= maxTokens) {
        reached += "${usage.totalTokens} tokens of maxTokens = $maxTokens"
        parameters += "maxTokens"
    }
    if (maxCost != null && cost != null && cost >= maxCost) {
        reached += "cost $cost of maxCost = $maxCost"
        parameters += "maxCost"
    }
    if (reached.isEmpty()) {
        return "Run budget reached after ${usage.totalTokens} tokens. Raise the limits in $where or shorten the task."
    }
    return "Run budget reached: used ${reached.joinToString(" and ")}. " +
        "Raise ${parameters.joinToString(" and ")} in $where or shorten the task."
}

internal class BudgetMeter(
    val maxTokens: Int?,
    val maxCost: Double?,
    val pricing: TokenPricing?,
) {
    private var used = Usage()

    @Synchronized
    fun check() {
        val cost = pricing?.cost(used)
        if ((maxTokens != null && used.totalTokens >= maxTokens) ||
            (maxCost != null && cost != null && cost >= maxCost)
        ) {
            throw BudgetExceededException(used, cost, maxTokens, maxCost, scoped = true)
        }
    }

    @Synchronized
    fun charge(usage: Usage) {
        used += usage
    }
}

internal class BudgetScope(
    val meters: List<BudgetMeter>,
) : kotlin.coroutines.AbstractCoroutineContextElement(BudgetScope) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<BudgetScope>
}

/**
 * Experimental runtime seam, not for applications: how a runtime honours enclosing [withBudget] scopes around each
 * provider call, calling [check] before the call and [charge] after it. Applications set budgets with [withBudget]
 * or `budgetMiddleware`.
 */
@ExperimentalKaitApi
public object RunBudget {
    /** Throws [BudgetExceededException] when an enclosing withBudget scope is spent; no-op outside one. */
    public suspend fun check() {
        kotlinx.coroutines.currentCoroutineContext()[BudgetScope]?.meters?.forEach { it.check() }
    }

    /** Charges provider [usage] to every enclosing withBudget scope; no-op outside one. */
    public suspend fun charge(usage: Usage) {
        kotlinx.coroutines.currentCoroutineContext()[BudgetScope]?.meters?.forEach { it.charge(usage) }
    }
}

/**
 * Soft ceiling shared by every invoke inside [block], including parallel
 * children and nested scopes (both limits apply). Checked before each
 * provider call and charged after it, so every call already in flight
 * when the limit is crossed completes: the overshoot is bounded by the
 * calls in flight, one call when calls are sequential. Composes with
 * per-run `budgetMiddleware` limits from
 * kait-core; runtimes honour it through the experimental [RunBudget].
 * A missing limit, a limit that is not positive, or maxCost without
 * pricing throws IllegalArgumentException; a spent budget throws
 * [BudgetExceededException] (KAIT-E111).
 * Only provider calls made by the agent loop are charged: cached
 * responses a wrapper returns without calling the provider, usage a
 * wrapper adds, and streamed calls that fail part-way are not charged.
 */
public suspend fun <T> withBudget(
    maxTokens: Int? = null,
    maxCost: Double? = null,
    pricing: TokenPricing? = null,
    block: suspend () -> T,
): T {
    require(maxTokens != null || maxCost != null) {
        "withBudget needs a limit: pass maxTokens, maxCost, or both."
    }
    require(maxTokens == null || maxTokens > 0) { "maxTokens must be positive." }
    require(maxCost == null || maxCost > 0.0) { "maxCost must be positive." }
    require(maxCost == null || pricing != null) {
        "maxCost needs prices: pass pricing = TokenPricing(inputPerMillionTokens, outputPerMillionTokens)."
    }
    val parent = kotlinx.coroutines.currentCoroutineContext()[BudgetScope]
    val scope = BudgetScope((parent?.meters ?: emptyList()) + BudgetMeter(maxTokens, maxCost, pricing))
    return kotlinx.coroutines.withContext(scope) { block() }
}
