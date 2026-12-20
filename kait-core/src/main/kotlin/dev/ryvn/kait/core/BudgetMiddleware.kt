package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.Usage

/**
 * Middleware enforcing a soft per-run token/cost ceiling: every model call already in flight when the limit is crossed
 * completes, so the overshoot is bounded by the calls in flight, one call when calls are sequential as in the agent
 * loop. It checks before each model
 * call and after one that asks for tools, in the agent loop and on the managed model port of a run scope alike. A call
 * without usage is estimated with [estimator], and so is the output of one reporting 0 output tokens for a reply with
 * text or tool calls. For a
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
        val counted = budgetedUsage(response.usage, request.messages, response.message, estimator)
        return if (counted == response.usage) response else response.withUsage(counted)
    }

    override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: C): AgentState {
        val last = state.messages.lastOrNull()
        if (last is Message.Assistant && last.toolCalls.isNotEmpty()) checkBudget(state.usage)
        return state
    }

    /** Throws [BudgetExceededException] when [usage] reached a limit. */
    private fun checkBudget(usage: Usage) {
        val cost = pricing?.cost(usage)
        val tokensReached = maxTokens != null && usage.totalTokens >= maxTokens
        val costReached = maxCost != null && cost != null && cost >= maxCost
        if (tokensReached || costReached) throw BudgetExceededException(usage, cost, maxTokens, maxCost)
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
