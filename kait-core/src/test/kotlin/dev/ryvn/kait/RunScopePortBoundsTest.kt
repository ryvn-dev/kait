@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
private data class BoundsOrder(val id: String)

class RunScopePortBoundsTest {
    private val executions = AtomicInteger(0)

    private fun tenTokenModel() = FakeModel { _ ->
        ModelResponse(Message.Assistant("step"), Usage(10, 10), FinishReason.Stop)
    }

    private fun agent(model: ChatModel, attempts: Int = 64) = createAgent {
        this.model = model
        maxProviderAttempts = attempts
        tools {
            writeTool<BoundsOrder>("create_order", "Create an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { input, _, _ ->
                executions.incrementAndGet()
                "created ${input.id}"
            }
        }
    }

    private val order = ToolCall("c1", "create_order", buildJsonObject { put("id", "7") })

    private fun assertOutsideScope(error: KaitConfigurationException) {
        assertEquals("KAIT-E125", error.code)
        assertTrue(error.message!!.contains("coroutineScope { async { } }"), error.message)
    }

    @Test
    fun `a model port called from a coroutine outside the scope is refused and the model is not called`(): Unit = runBlocking {
        val model = tenTokenModel()
        val error = assertFailsWith<KaitConfigurationException> {
            agent(model).runScope {
                val port = this.model
                CoroutineScope(Dispatchers.Default).async { port.ask("detached") }.await()
            }
        }
        assertOutsideScope(error)
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a tool port called from a coroutine outside the scope is refused and the tool does not run`(): Unit = runBlocking {
        val error = assertFailsWith<KaitConfigurationException> {
            agent(tenTokenModel()).runScope {
                val port = tools
                CoroutineScope(Dispatchers.Default).async { port.call(order, step = 0, index = 0) }.await()
            }
        }
        assertOutsideScope(error)
        assertEquals(0, executions.get())
    }

    @Test
    fun `ports kept after the scope returned are refused`() = runTest {
        val model = tenTokenModel()
        val (modelPort, toolPort) = agent(model).runScope { this.model to tools }
        assertEquals(ExecutionGuarantees.Managed, modelPort.guarantees)
        assertOutsideScope(assertFailsWith<KaitConfigurationException> { modelPort.ask("late") })
        assertOutsideScope(assertFailsWith<KaitConfigurationException> { toolPort.call(order, step = 0, index = 0) })
        assertEquals(0, model.requests.size)
        assertEquals(0, executions.get())
    }

    @Test
    fun `a port called under NonCancellable inside the scope is refused`() = runTest {
        val model = tenTokenModel()
        val error = assertFailsWith<KaitConfigurationException> {
            agent(model).runScope {
                withContext(NonCancellable) { this@runScope.model.ask("cleanup") }
            }
        }
        assertOutsideScope(error)
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `structured child coroutines keep the provider attempt cap`() = runTest {
        val model = tenTokenModel()
        val outcomes = agent(model, attempts = 2).runScope {
            coroutineScope {
                List(3) { async { runCatching { this@runScope.model.ask("parallel") } } }.awaitAll()
            }
        }
        assertEquals(2, outcomes.count { it.isSuccess })
        assertIs<LimitExceededException>(outcomes.single { it.isFailure }.exceptionOrNull())
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `structured child coroutines keep the shared budget`() = runTest {
        val model = tenTokenModel()
        val outcomes = withBudget(maxTokens = 25) {
            agent(model).runScope {
                coroutineScope {
                    listOf("one", "two", "three").map { prompt ->
                        async { runCatching { this@runScope.model.ask(prompt) } }.await()
                    }
                }
            }
        }
        assertEquals(listOf(true, true, false), outcomes.map { it.isSuccess })
        assertIs<BudgetExceededException>(outcomes.last().exceptionOrNull())
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `structured child coroutines keep the run deadline and child scopes keep their ports`() = runTest {
        val agent = createAgent {
            model = FakeModel { _ -> awaitCancellation() }
            maxRetries = 0
            timeout = 2.seconds
        }
        val start = testScheduler.currentTime
        val error = assertFailsWith<KaitTimeoutException> {
            agent.runScope {
                childScope {
                    coroutineScope { async { model.ask("hangs") }.await() }
                }
            }
        }
        assertEquals("KAIT-E103", error.code)
        assertEquals(2_000, testScheduler.currentTime - start)
    }
}
