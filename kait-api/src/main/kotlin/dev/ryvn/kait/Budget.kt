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
    /** Tokens counted against the budget when it was reached. */
    public val usage: Usage,
    /** Recorded cost, or null when no pricing applied. */
    public val cost: Double?,
    /** Token ceiling that was reached, or null when only a cost ceiling applied. */
    public val maxTokens: Int?,
    /** Cost ceiling that was reached, or null when only a token ceiling applied. */
    public val maxCost: Double?,
    internal val scoped: Boolean,
    because: String? = null,
) : KaitException(
    budgetMessage(usage, maxTokens, cost, maxCost, scoped) + because?.let { " The limit says: $it" }.orEmpty(),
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

    /** Experimental: a copy whose message ends with why the limit is there, as `budgetMiddleware(because = ...)` throws it. */
    @ExperimentalKaitApi
    public fun withReason(because: String): BudgetExceededException =
        BudgetExceededException(usage, cost, maxTokens, maxCost, scoped, because)
}

private fun budgetMessage(usage: Usage, maxTokens: Int?, cost: Double?, maxCost: Double?, scoped: Boolean = false): String {
    val where = if (scoped) "withBudget" else "budgetMiddleware"
    val stopped = if (scoped) {
        "The withBudget scope around this run reached its limit, so the run was stopped"
    } else {
        "The run reached its budgetMiddleware limit, so it was stopped"
    }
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
        return "$stopped: used ${usage.totalTokens} tokens. Shorten the task or its history, or raise the limits in $where."
    }
    return "$stopped: used ${reached.joinToString(" and ")}. " +
        "Shorten the task or its history, or raise ${parameters.joinToString(" and ")} in $where."
}

/** Counts in Long and costs in Double, so a scope past [Int.MAX_VALUE] tokens still trips; the exception's usage saturates. */
internal class BudgetMeter(
    val maxTokens: Int?,
    val maxCost: Double?,
    val pricing: TokenPricing?,
) {
    private var inputTokens = 0L
    private var outputTokens = 0L

    @Synchronized
    fun check() {
        val cost = pricing?.let {
            (inputTokens * it.inputPerMillionTokens + outputTokens * it.outputPerMillionTokens) / 1_000_000
        }
        if ((maxTokens != null && inputTokens + outputTokens >= maxTokens) ||
            (maxCost != null && cost != null && cost >= maxCost)
        ) {
            val used = Usage(saturated(inputTokens), saturated(outputTokens))
            throw BudgetExceededException(used, cost, maxTokens, maxCost, scoped = true)
        }
    }

    @Synchronized
    fun charge(usage: Usage) {
        inputTokens += usage.inputTokens
        outputTokens += usage.outputTokens
    }

    private fun saturated(count: Long): Int = count.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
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
 * responses a wrapper returns without calling the provider and usage a
 * wrapper adds are not. A call that fails is charged what the provider
 * reported before, or an estimate when it had begun to answer or was
 * cut off by a timeout or a cancellation; one the provider refused, or
 * that never reached it, is charged nothing.
 * Tokens are counted in Long and cost in Double, so the limits hold
 * past [Int.MAX_VALUE] tokens; the exception's usage saturates there.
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
