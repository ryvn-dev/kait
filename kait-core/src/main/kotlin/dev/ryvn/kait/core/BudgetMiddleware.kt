package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ExperimentalKaitApi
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
 * ceiling shared by several runs, use [dev.ryvn.kait.withBudget], or the overload with a key for runs in any process.
 * The returned middleware's class is internal, so these parameters are the only way to configure it.
 */
public fun <C> budgetMiddleware(
    maxTokens: Int? = null,
    maxCost: Double? = null,
    pricing: TokenPricing? = null,
    estimator: TokenEstimator = TokenEstimator.Approximate,
): AgentMiddleware<C> = BudgetMiddleware(maxTokens, maxCost, pricing, estimator)

/**
 * Experimental: [budgetMiddleware] for one run, with [because]: why the limit is there. It stands after the numbers in the
 * message of its [BudgetExceededException], as "The limit says: ...", and with the limit in the manifest, so write what is
 * true for every run. A blank one counts as none.
 */
@ExperimentalKaitApi
public fun <C> budgetMiddleware(
    maxTokens: Int? = null,
    maxCost: Double? = null,
    pricing: TokenPricing? = null,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    because: String?,
): AgentMiddleware<C> = BudgetMiddleware(maxTokens, maxCost, pricing, estimator, statedReason(because))

/**
 * Experimental: middleware enforcing a soft token ceiling over every run that [key] gives the same text, in every process on one
 * execution store. Put the period in the key, and the total starts again with the next one:
 *
 * ```kotlin
 * middleware { use(budgetMiddleware(maxTokens = 2_000_000, key = { user -> "tokens/${user.customerId}/${LocalDate.now()}" })) }
 * ```
 *
 * The total, input and output tokens together, is in the store the run is kept in, or the agent's `executionStore` for a run that
 * is not stored. It is read before each attempt of a model call and what the attempt used is added after it, an attempt that
 * failed included when it is known to have used something, and counted as `budgetMiddleware(maxTokens)` counts it. A child
 * agent's calls count toward the totals of the agents above it too, once when the key is the same.
 *
 * Guaranteed: a total that reached [maxTokens] stops the next model call of every run with that key, before the provider is asked,
 * with [dev.ryvn.kait.LimitExceededException] (KAIT-E102). A store that does not count fails the first call with KAIT-E249, and one
 * that did not take what an attempt used fails the call.
 *
 * Not guaranteed: no tokens are reserved, so calls in flight at the same time can each pass and take the total over [maxTokens]
 * by what they use, and a process that stops between an attempt and its count leaves that attempt out. For money or anything a
 * tool does, use `limitTotal`, which holds an amount before the call runs.
 *
 * A [maxTokens] that is not from 1 to 2^53, or an agent without an `executionStore`, fails with KAIT-E216 when the agent is built;
 * a key that is blank, longer than 512 characters or has a NUL character fails the call with KAIT-E250. [estimator] counts
 * what the provider did not report.
 */
@ExperimentalKaitApi
public fun <C> budgetMiddleware(
    maxTokens: Long,
    key: (C) -> String,
    estimator: TokenEstimator = TokenEstimator.Approximate,
): AgentMiddleware<C> = StoredBudgetMiddleware(maxTokens, key, estimator)

/**
 * Experimental: [budgetMiddleware] for every run of a [key], with [because]: why the limit is there. It stands after the
 * numbers in the message of its [dev.ryvn.kait.LimitExceededException], as "The limit says: ...", and with the limit in the
 * manifest, so write what is true for every key. A blank one counts as none.
 */
@ExperimentalKaitApi
public fun <C> budgetMiddleware(
    maxTokens: Long,
    key: (C) -> String,
    estimator: TokenEstimator = TokenEstimator.Approximate,
    because: String?,
): AgentMiddleware<C> = StoredBudgetMiddleware(maxTokens, key, estimator, statedReason(because))

internal class BudgetMiddleware<C>(
    internal val maxTokens: Int?,
    internal val maxCost: Double?,
    private val pricing: TokenPricing?,
    private val estimator: TokenEstimator,
    internal val because: String? = null,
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
    @OptIn(ExperimentalKaitApi::class)
    fun check(counted: TokenTotals) {
        val cost = pricing?.let { counted.cost(it) }
        val tokensReached = maxTokens != null && counted.total >= maxTokens
        val costReached = maxCost != null && cost != null && cost >= maxCost
        if (!tokensReached && !costReached) return
        val reached = BudgetExceededException(counted.usage, cost, maxTokens, maxCost)
        throw because?.let(reached::withReason) ?: reached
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
