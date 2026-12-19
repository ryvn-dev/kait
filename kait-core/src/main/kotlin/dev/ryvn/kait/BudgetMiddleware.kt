package dev.ryvn.kait

/** Per-million-token prices used to convert [Usage] to cost. */
public data class TokenPricing(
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

    /** Recorded cost, or null when no pricing applied. */
    public fun cost(usage: Usage): Double =
        (usage.inputTokens * inputPerMillionTokens + usage.outputTokens * outputPerMillionTokens) / 1_000_000
}

/** Thrown when a token or cost budget ceiling is reached (KAIT-E111). */
public class BudgetExceededException internal constructor(
    /** Token usage recorded for the run or call. */
    public val usage: Usage,
    /** Token ceiling that was reached, or null when only a cost ceiling applied. */
    public val maxTokens: Int?,
    /** Recorded cost, or null when no pricing applied. */
    public val cost: Double?,
    /** Cost ceiling that was reached, or null when only a token ceiling applied. */
    public val maxCost: Double?,
    internal val scoped: Boolean,
) : KaitException(
    budgetMessage(usage, maxTokens, cost, maxCost, scoped),
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E111",
) {
    public constructor(
        usage: Usage,
        maxTokens: Int?,
        cost: Double?,
        maxCost: Double?,
    ) : this(usage, maxTokens, cost, maxCost, scoped = false)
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

/** Middleware enforcing a soft per-run token/cost ceiling; may overshoot by one model call. */
public fun <C> budgetMiddleware(
    maxTokens: Int? = null,
    maxCost: Double? = null,
    pricing: TokenPricing? = null,
    estimator: TokenEstimator = TokenEstimator.Approximate,
): AgentMiddleware<C> = BudgetMiddleware(maxTokens, maxCost, pricing, estimator)

internal class BudgetMiddleware<C>(
    private val maxTokens: Int?,
    private val maxCost: Double?,
    private val pricing: TokenPricing?,
    private val estimator: TokenEstimator,
) : AgentMiddleware<C> {
    init {
        require(maxTokens != null || maxCost != null) {
            "budgetMiddleware needs a limit: pass maxTokens, maxCost, or both."
        }
        require(maxTokens == null || maxTokens > 0) { "maxTokens must be positive." }
        require(maxCost == null || maxCost > 0.0) { "maxCost must be positive." }
        require(maxCost == null || pricing != null) {
            "maxCost needs prices: pass pricing = TokenPricing(inputPerMillionTokens, outputPerMillionTokens)."
        }
    }

    override suspend fun beforeModel(state: AgentState, context: C): AgentState {
        checkBudget(state.usage)
        return state
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val response = handler(request)
        if (response.usage != null) return response
        return response.copy(
            usage = Usage(estimator.estimate(request.messages), estimator.estimate(listOf(response.message))),
        )
    }

    override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: C): AgentState {
        val last = state.messages.lastOrNull()
        if (last is Message.Assistant && last.toolCalls.isNotEmpty()) checkBudget(state.usage)
        return state
    }

    private fun checkBudget(usage: Usage) {
        val cost = pricing?.cost(usage)
        val tokensReached = maxTokens != null && usage.totalTokens >= maxTokens
        val costReached = maxCost != null && cost != null && cost >= maxCost
        if (tokensReached || costReached) throw BudgetExceededException(usage, maxTokens, cost, maxCost)
    }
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
            throw BudgetExceededException(used, maxTokens, cost, maxCost, scoped = true)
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

/** Experimental: how a runtime honours enclosing [withBudget] scopes around each provider call. */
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
 * provider call and charged after it, so parallel calls already in flight
 * can overshoot. Composes with per-invoke [budgetMiddleware] limits.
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
