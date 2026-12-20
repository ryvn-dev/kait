@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class BoundsLookup(val key: String)

/**
 * What each bound does to model calls made in parallel on a run scope's port. A budget is charged after a call, so
 * every call already in flight when the limit is crossed completes; call limits, the attempt cap and the deadline
 * are not overshot.
 */
class ParallelCallBoundsTest {
    private val providerCalls = AtomicInteger(0)

    /** Holds every call in the provider until [inFlight] calls are there at once, then answers each with 60 tokens. */
    private fun heldModel(inFlight: Int): ChatModel {
        val allIn = CompletableDeferred<Unit>()
        return FakeModel { _ ->
            if (providerCalls.incrementAndGet() == inFlight) allIn.complete(Unit)
            allIn.await()
            ModelResponse(Message.Assistant("ok"), Usage(30, 30), FinishReason.Stop)
        }
    }

    private suspend fun KaitRunScope<Unit>.askInParallel(calls: Int): List<Result<ModelResponse>> = coroutineScope {
        List(calls) { index -> async { runCatching { model.ask("q$index") } } }.awaitAll()
    }

    @Test
    fun `withBudget lets every parallel call already in flight complete, so the overshoot is the calls in flight`() = runTest {
        val agent = createAgent { model = heldModel(inFlight = 5); maxRetries = 0 }

        val (outcomes, spent, next) = withBudget(maxTokens = 100) {
            agent.runScope {
                val outcomes = askInParallel(5)
                Triple(outcomes, usage.totalTokens, runCatching { model.ask("after") })
            }
        }

        assertEquals(5, outcomes.count { it.isSuccess })
        assertEquals(300, spent)
        assertEquals("KAIT-E111", assertIs<BudgetExceededException>(next.exceptionOrNull()).code)
        assertEquals(5, providerCalls.get())
    }

    @Test
    fun `budgetMiddleware lets every parallel port call already in flight complete, and the next call fails`() = runTest {
        val agent = createAgent {
            model = heldModel(inFlight = 5)
            maxRetries = 0
            middleware { use(budgetMiddleware(maxTokens = 100)) }
        }

        val (outcomes, spent, next) = agent.runScope {
            val outcomes = askInParallel(5)
            Triple(outcomes, usage.totalTokens, runCatching { model.ask("after") })
        }

        assertEquals(5, outcomes.count { it.isSuccess })
        assertEquals(300, spent)
        assertEquals("KAIT-E111", assertIs<BudgetExceededException>(next.exceptionOrNull()).code)
        assertEquals(5, providerCalls.get())
    }

    @Test
    fun `sequential calls overshoot either budget by the one call that crosses it`() = runTest {
        val sequential = FakeModel { _ ->
            providerCalls.incrementAndGet()
            ModelResponse(Message.Assistant("ok"), Usage(30, 30), FinishReason.Stop)
        }
        val shared = createAgent { model = sequential; maxRetries = 0 }
        val perRun = createAgent {
            model = sequential
            maxRetries = 0
            middleware { use(budgetMiddleware(maxTokens = 100)) }
        }

        val sharedSpent = withBudget(maxTokens = 100) {
            shared.runScope {
                model.ask("one")
                model.ask("two")
                assertFailsWith<BudgetExceededException> { model.ask("three") }
                usage.totalTokens
            }
        }
        val perRunSpent = perRun.runScope {
            model.ask("one")
            model.ask("two")
            assertFailsWith<BudgetExceededException> { model.ask("three") }
            usage.totalTokens
        }

        assertEquals(120, sharedSpent)
        assertEquals(120, perRunSpent)
        assertEquals(4, providerCalls.get())
    }

    @Test
    fun `a model call limit is not overshot by parallel calls`() = runTest {
        val agent = createAgent {
            model = heldModel(inFlight = 2)
            maxRetries = 0
            middleware { use(modelCallLimitMiddleware(maxModelCalls = 2)) }
        }

        val outcomes = agent.runScope { askInParallel(5) }

        assertEquals(2, outcomes.count { it.isSuccess })
        assertTrue(outcomes.filter { it.isFailure }.all { it.exceptionOrNull() is LimitExceededException })
        assertEquals(2, providerCalls.get())
    }

    @Test
    fun `a tool call limit is not overshot by parallel tool port calls`() = runTest {
        val allIn = CompletableDeferred<Unit>()
        val ran = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel.scripted("unused")
            tools {
                readTool<BoundsLookup>("lookup", "Look up a key") { input ->
                    if (ran.incrementAndGet() == 2) allIn.complete(Unit)
                    allIn.await()
                    "found ${input.key}"
                }
            }
            middleware { use(toolCallLimitMiddleware(maxToolCalls = 2)) }
        }

        val results = agent.runScope {
            coroutineScope {
                List(5) { index ->
                    async {
                        runCatching {
                            tools.call(ToolCall("c$index", "lookup", buildJsonObject { put("key", "k$index") }), step = 0, index = index)
                        }
                    }
                }.awaitAll()
            }
        }

        assertEquals(2, ran.get())
        assertEquals(2, results.count { it.getOrNull()?.isError == false })
    }

    @Test
    fun `the provider attempt cap is not overshot by parallel calls`() = runTest {
        val agent = createAgent {
            model = heldModel(inFlight = 2)
            maxRetries = 0
            maxProviderAttempts = 2
        }

        val outcomes = agent.runScope { askInParallel(5) }

        assertEquals(2, outcomes.count { it.isSuccess })
        assertTrue(outcomes.filter { it.isFailure }.all { it.exceptionOrNull() is LimitExceededException })
        assertEquals(2, providerCalls.get())
    }

    @Test
    fun `the run deadline cancels every parallel call in flight instead of letting it complete`() = runTest {
        val cancelled = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel { _ ->
                providerCalls.incrementAndGet()
                try {
                    awaitCancellation()
                } finally {
                    cancelled.incrementAndGet()
                }
            }
            maxRetries = 0
            timeout = 2.seconds
        }
        val start = testScheduler.currentTime

        val error = assertFailsWith<KaitTimeoutException> { agent.runScope { askInParallel(3) } }

        assertEquals("KAIT-E103", error.code)
        assertEquals(2_000, testScheduler.currentTime - start)
        assertEquals(3, providerCalls.get())
        assertEquals(3, cancelled.get())
    }
}
