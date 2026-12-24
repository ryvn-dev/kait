@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.Usage
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The most tokens the runs that share a stored total may use together. It has no hook of its own: [ModelCaller] checks the
 * total before each attempt of a model call and adds what the attempt used after it.
 */
internal class StoredBudgetMiddleware<C>(
    val maxTokens: Long,
    val key: (C) -> String,
    val estimator: TokenEstimator,
    val because: String? = null,
) : AgentMiddleware<C> {
    init {
        if (maxTokens !in 1..LARGEST_TOTAL) {
            throw KaitConfigurationException(
                "KAIT-E216",
                "budgetMiddleware got maxTokens $maxTokens for every run of a key, which is not a whole number from 1 to $LARGEST_TOTAL " +
                    "(2^53), so the budget was not declared. Pass the most tokens, input and output together, the runs may use.",
            )
        }
    }
}

/** Refuses a token limit over every run in [middleware] for an agent without an execution store: nothing would keep its total. */
internal fun requireStoreForBudgets(middleware: List<AgentMiddleware<*>>, store: ExecutionStore?) {
    if (store != null || middleware.none { it is StoredBudgetMiddleware<*> }) return
    throw KaitConfigurationException(
        "KAIT-E216",
        "budgetMiddleware(maxTokens, key) counts over every run but no executionStore is set, so its total could not be kept and " +
            "the agent was not built. Set executionStore = InMemoryExecutionStore() for one process, or a JdbcExecutionStore to " +
            "count over several. For a limit on one run, leave out key.",
    )
}

/** The token limit [name] for one run: its total is in [store], under the key [keyOf] gives at each attempt. */
internal class StoredBudget(
    val name: String,
    val maxTokens: Long,
    val estimator: TokenEstimator,
    val store: ExecutionStore,
    val because: String?,
    private val keyOf: () -> String,
) {
    /** The total the next attempt counts toward; one that no store keeps is KAIT-E250. */
    fun key(): String = keyOf().also { key ->
        val wrong = when {
            isTotalKey(key) -> return key
            key.isBlank() -> "a blank key"
            else -> "a key of ${key.length} characters, which is over 512 or has a NUL character"
        }
        throw KaitConfigurationException(
            "KAIT-E250",
            "The model was not asked: limit '$name' got $wrong. Return from budgetMiddleware's key a text of 1 to 512 characters that " +
                "names the total alone: what is counted, for whom and in which period, such as \"tokens/customer-7/2026-12-24\".",
        )
    }
}

/** The token limits over every run that [middleware] sets for a run with [context], whose totals [store] keeps. */
internal fun <C> storedBudgets(middleware: List<AgentMiddleware<C>>, context: C, store: ExecutionStore?): List<StoredBudget> {
    if (store == null) return emptyList()
    return middleware.filterIsInstance<StoredBudgetMiddleware<C>>().mapIndexed { index, budget ->
        StoredBudget("$STORED_TOKENS#${index + 1}", budget.maxTokens, budget.estimator, store, budget.because) { budget.key(context) }
    }
}

/** The manifest's name for the kind of a token limit over every run. */
internal const val STORED_TOKENS: String = "budgetTotalTokens"

/**
 * What one attempt of a model call counts toward the stored totals of [budgets], those of the runs above first. The keys are
 * read once, so an attempt that ends in the next period counts in the one it started in, and budgets with one key count it once.
 */
internal class StoredCharges(budgets: List<StoredBudget>, private val cleanupTimeout: Duration?) {
    private val byKey: Map<String, List<StoredBudget>> = budgets.groupBy { it.key() }

    /** Throws [LimitExceededException] when a total is used up. Runs that ask at the same time may each pass. */
    suspend fun check() {
        for ((key, budgets) in byKey) {
            val total = budgets.first().store.addToLimitTotal(key, 0)
            val reached = budgets.firstOrNull { total.used + total.held >= it.maxTokens } ?: continue
            throw LimitExceededException(
                "The runs that share limit '${reached.name}' used their ${reached.maxTokens} tokens " +
                    "(budgetMiddleware(maxTokens, key), every run with the same key), so the model was not asked. Start the work again " +
                    "in the next period of the key, or raise maxTokens when the runs need more." + reasonText(reached.because),
            )
        }
    }

    /** Adds what an attempt of [sent] that brought [reply] and [reported] used, though the run is cancelled. */
    suspend fun charge(reported: Usage?, sent: List<Message>, reply: Message.Assistant) {
        if (byKey.isEmpty()) return
        despiteCancellation(cleanupTimeout) {
            for ((key, budgets) in byKey) {
                val used = budgetedUsage(reported, sent, reply, budgets.first().estimator)
                val tokens = (used.inputTokens.toLong() + used.outputTokens).coerceAtLeast(0)
                if (tokens > 0) budgets.first().store.addToLimitTotal(key, tokens)
            }
        }
    }

    /**
     * [charge] for an attempt that failed with [error], which stays the failure of the call when it is a cancellation; any
     * other gives way to a store that did not take the charge, so that no retry goes on uncounted.
     */
    suspend fun chargeFailed(error: Throwable, reported: Usage?, sent: List<Message>, reply: Message.Assistant) {
        try {
            charge(reported, sent, reply)
        } catch (failure: Exception) {
            if (error is CancellationException) {
                error.addSuppressed(failure)
            } else {
                // Coroutines copy a failure on its way and keep the first one as the cause, so a note on a copy is lost.
                (failure.cause?.takeIf { it.javaClass == failure.javaClass } ?: failure).addSuppressed(error)
                throw failure
            }
        }
    }
}
