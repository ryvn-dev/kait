package dev.ryvn.kait

public data class TokenPricing(
    public val inputPerMillionTokens: Double,
    public val outputPerMillionTokens: Double,
) {
    init {
        require(inputPerMillionTokens >= 0.0 && outputPerMillionTokens >= 0.0) {
            "TokenPricing prices must be zero or positive amounts per million tokens."
        }
    }

    public fun cost(usage: Usage): Double =
        (usage.inputTokens * inputPerMillionTokens + usage.outputTokens * outputPerMillionTokens) / 1_000_000
}

public class BudgetExceededException(
    public val usage: Usage,
    public val maxTokens: Int?,
    public val cost: Double?,
    public val maxCost: Double?,
) : KaitException(
    budgetMessage(usage, maxTokens, cost, maxCost),
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E111",
)

private fun budgetMessage(usage: Usage, maxTokens: Int?, cost: Double?, maxCost: Double?): String {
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
        return "Run budget reached after ${usage.totalTokens} tokens. Raise the limits in budgetMiddleware or shorten the task."
    }
    return "Run budget reached: used ${reached.joinToString(" and ")}. " +
        "Raise ${parameters.joinToString(" and ")} in budgetMiddleware or shorten the task."
}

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
