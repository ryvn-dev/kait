@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/** What an attempt is known to have used counts against every budget, though the attempt failed. */
class FailedAttemptBudgetTest {
    /** Answers attempt n, from 0, with [stream] or [complete] of n. */
    private class Provider(
        val stream: (Int) -> Flow<ModelChunk> = { flowOf(ModelChunk("done", usage = Usage(10, 5))) },
        val complete: suspend (Int) -> ModelResponse = { ModelResponse(Message.Assistant("done"), Usage(10, 5)) },
    ) : ChatModel {
        val attempts = AtomicInteger()
        override suspend fun complete(request: ModelRequest): ModelResponse = complete(attempts.getAndIncrement())
        override fun stream(request: ModelRequest): Flow<ModelChunk> = flow { emitAll(stream(attempts.getAndIncrement())) }
    }

    /** Reports 50 input tokens, then breaks, for the first attempt; answers the next. */
    private fun breaking(): Provider = Provider(
        stream = { attempt ->
            if (attempt > 0) flowOf(ModelChunk("done", usage = Usage(10, 5))) else flow {
                emit(ModelChunk(usage = Usage(50, 0)))
                throw ProviderException(503, "the connection broke")
            }
        },
    )

    private fun agent(provider: Provider, maxTokens: Int? = null, settings: SimpleAgentBuilder = {}): SimpleAgent = createAgent {
        model = provider
        maxRetries = 0
        middleware {
            maxTokens?.let { use(budgetMiddleware(maxTokens = it)) }
            use(retryMiddleware(maxRetries = 2, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        }
        settings()
    }

    private suspend fun SimpleAgent.last(message: String): AgentEvent.Completed =
        assertIs<AgentEvent.Completed>(stream(message).toList().last())

    @Test
    fun `usage a provider reported before an attempt broke is counted once, and not sent past the budget`() = runBlocking {
        val within = breaking()
        val usage = agent(within, maxTokens = 1_000).last("Hi").usage
        assertEquals(60 to 5, usage.inputTokens to usage.outputTokens)
        assertEquals(2, within.attempts.get())

        val over = breaking()
        val spent = assertFailsWith<BudgetExceededException> { agent(over, maxTokens = 50).last("Hi") }
        assertEquals(50, spent.usage.inputTokens)
        assertEquals(1, over.attempts.get(), "a retry was sent over a spent budget")
    }

    @Test
    fun `an attempt cut off by its timeout counts as an estimate of what was sent`() = runBlocking {
        val provider = Provider(complete = { attempt ->
            if (attempt == 0) awaitCancellation() else ModelResponse(Message.Assistant("done"), Usage(10, 5))
        })

        val usage = agent(provider, maxTokens = 10_000) { modelCallTimeout = 50.milliseconds }.invoke("x".repeat(400)).usage

        assertEquals(110 to 5, usage.inputTokens to usage.outputTokens)
    }

    @Test
    fun `an attempt the provider refused costs nothing`() = runBlocking {
        val provider = Provider(complete = { attempt ->
            if (attempt == 0) throw RateLimitException(null, "slow down") else ModelResponse(Message.Assistant("done"), Usage(10, 5))
        })

        val usage = agent(provider, maxTokens = 10_000).invoke("x".repeat(400)).usage

        assertEquals(10 to 5, usage.inputTokens to usage.outputTokens)
    }

    @Test
    fun `without a budget only what the provider reported is in the usage`() = runBlocking {
        assertEquals(60, agent(breaking()).last("Hi").usage.inputTokens)
        val silent = Provider(complete = { attempt ->
            if (attempt == 0) awaitCancellation() else ModelResponse(Message.Assistant("done"), Usage(10, 5))
        })
        assertEquals(10, agent(silent) { modelCallTimeout = 50.milliseconds }.invoke("x".repeat(400)).usage.inputTokens)
    }

    @Test
    fun `a withBudget scope counts a failed attempt`() = runBlocking {
        val provider = breaking()

        val over = assertFailsWith<BudgetExceededException> { withBudget(maxTokens = 50) { agent(provider).last("Hi") } }

        assertEquals(50, over.usage.inputTokens)
        assertEquals(1, provider.attempts.get())
    }

    @Test
    fun `a turn kept after a failed call resumes with what the call used`() = runBlocking {
        val cuts = listOf<AgentBuilder<Customer>.() -> Unit>({ modelCallTimeout = 100.milliseconds }, { timeout = 100.milliseconds })
        for (cut in cuts) {
            val store = InMemoryExecutionStore()
            val provider = Provider(complete = { attempt ->
                if (attempt == 0) awaitCancellation() else ModelResponse(Message.Assistant("done"), Usage(10, 5))
            })
            fun agent(settings: AgentBuilder<Customer>.() -> Unit = {}) = createAgent<Customer> {
                model = provider
                executionStore = store
                maxRetries = 0
                middleware { use(budgetMiddleware(maxTokens = 10_000)) }
                settings()
            }
            val alice = Customer("alice")
            assertFailsWith<KaitTimeoutException> { agent(cut).start("x".repeat(400), alice, "r1", owner = aliceOwner) }

            val usage = assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner)).result.usage

            assertEquals(110 to 5, usage.inputTokens to usage.outputTokens)
        }
    }
}

private typealias SimpleAgentBuilder = AgentBuilder<Unit>.() -> Unit
