package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.Usage
import kotlinx.coroutines.currentCoroutineContext

/**
 * Middleware enforcing a soft per-run token/cost ceiling: every model call already in flight when the limit is crossed
 * completes, so the overshoot is bounded by the calls in flight, one call when calls are sequential as in the agent
 * loop. It checks before each model
 * call and after one that asks for tools, in the agent loop and on the managed model port of a run scope alike. A call
 * without usage is estimated with [estimator], and so is the output of one reporting 0 output tokens for a reply with
 * text or tool calls. In the built-in runtime the run's tokens are counted in Long and its cost in Double, so the
 * limits hold past [Int.MAX_VALUE] tokens; the exception's usage saturates there. For a
 * ceiling shared by several runs, use [dev.ryvn.kait.withBudget]. The returned middleware's class is internal, so these parameters are
 * the only way to configure it.
 */
public fun <C> budgetMiddleware(
    maxTokens: Int? = null,
    maxCost: Double? = null,
    pricing: TokenPricing? = null,
    estimator: TokenEstimator = TokenEstimator.Approximate,
): AgentMiddleware<C> = BudgetMiddleware(maxTokens, maxCost, pricing, estimator)

internal class BudgetMiddleware<C>(
    internal val maxTokens: Int?,
    internal val maxCost: Double?,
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
        return estimated(handler(request), request.messages)
    }

    /** [response] to [sent] with the usage this budget counts for it: estimated where the provider reported none. */
    fun estimated(response: ModelResponse, sent: List<Message>): ModelResponse {
        val counted = budgetedUsage(response.usage, sent, response.message, estimator)
        return if (counted == response.usage) response else response.withUsage(counted)
    }

    override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: C): AgentState {
        val last = state.messages.lastOrNull()
        if (last is Message.Assistant && last.toolCalls.isNotEmpty()) checkBudget(state.usage)
        return state
    }

    /**
     * Throws [BudgetExceededException] when the run's usage reached a limit. Counts come from the run's Long totals, at
     * least [usage], so a run past [Int.MAX_VALUE] tokens compares at its real size; the exception's usage saturates.
     */
    private suspend fun checkBudget(usage: Usage) {
        val run = currentCoroutineContext()[KaitRun] as? LoopRun
        check((run?.tokens?.get() ?: TokenTotals()).atLeast(usage))
    }

    /** Throws [BudgetExceededException] when [counted], a run's tokens so far, reached a limit. */
    fun check(counted: TokenTotals) {
        val cost = pricing?.let { counted.cost(it) }
        val tokensReached = maxTokens != null && counted.total >= maxTokens
        val costReached = maxCost != null && cost != null && cost >= maxCost
        if (tokensReached || costReached) throw BudgetExceededException(counted.usage, cost, maxTokens, maxCost)
    }
}

/**
 * Usage a budget counts for one call: an estimate when the provider reported none, and the reported input with an
 * estimated output when it reported 0 output tokens for a reply that has text or tool calls.
 */
internal fun budgetedUsage(
    reported: Usage?,
    sent: List<Message>,
    reply: Message.Assistant,
    estimator: TokenEstimator,
): Usage {
    if (reported == null) return Usage(estimator.estimate(sent), estimator.estimate(listOf(reply)))
    val unreportedOutput = reported.outputTokens == 0 && (reply.text.isNotEmpty() || reply.toolCalls.isNotEmpty())
    return if (unreportedOutput) reported.withOutputTokens(estimator.estimate(listOf(reply))) else reported
}
