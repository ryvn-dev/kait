package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BudgetMiddlewareTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun toolStep(usage: Usage, text: String = ""): FakeStep =
        FakeStep.ToolCallStep(name = "lookup", arguments = city, text = text, usage = usage)

    @Test
    fun `run under the limit completes with usage unchanged`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(toolStep(Usage(10, 5)), FakeStep.reply("Done."))
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 1_000)) }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(Usage(20, 10), result.usage)
    }

    @Test
    fun `final answer over the limit is still returned`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.Reply("Long answer.", usage = Usage(40, 60)))
            middleware { use(budgetMiddleware(maxTokens = 10)) }
        }
        val result = agent.invoke("go")
        assertEquals("Long answer.", result.text)
        assertEquals(100, result.usage.totalTokens)
    }

    @Test
    fun `maxCost uses pricing and reports cost`() = runTest {
        val pricing = TokenPricing(inputPerMillionTokens = 2.0, outputPerMillionTokens = 4.0)
        assertEquals(1.0, pricing.cost(Usage(250_000, 125_000)))
        var executed = false
        val agent = createAgent {
            model = FakeModel.ofSteps(toolStep(Usage(250_000, 125_000)))
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    executed = true
                    "pong"
                }
            }
            middleware { use(budgetMiddleware(maxCost = 1.0, pricing = pricing)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertFalse(executed)
        assertEquals(1.0, error.cost)
        assertEquals(1.0, error.maxCost)
        assertEquals(RunOutcome.BudgetExceeded, error.outcome)
        assertNull(error.maxTokens)
        assertTrue(error.message!!.contains("maxCost"))
    }

    @Test
    fun `tool loop stops with BudgetExceededException once the limit is crossed`() = runTest {
        var executed = false
        val model = FakeModel.ofSteps(toolStep(Usage(10, 5)), FakeStep.reply("unreachable"))
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    executed = true
                    "pong"
                }
            }
            middleware { use(budgetMiddleware(maxTokens = 15)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertFalse(executed)
        assertEquals(1, model.requests.size)
        assertEquals(Usage(10, 5), error.usage)
        assertEquals(15, error.maxTokens)
        assertNull(error.cost)
        assertTrue(error.message!!.contains("maxTokens"))
    }

    @Test
    fun `missing provider usage is estimated and counted`() = runTest {
        var calls = 0
        val model = FakeModel {
            calls++
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("call_$calls", "lookup", city))),
                usage = null,
                finishReason = FinishReason.ToolCalls,
            )
        }
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 10)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertEquals(2, model.requests.size)
        assertEquals(Usage(10, 12), error.usage)
    }

    @Test
    fun `construction fails without a limit and when maxCost has no pricing`() {
        assertFailsWith<IllegalArgumentException> { budgetMiddleware<Unit>() }
        assertFailsWith<IllegalArgumentException> { budgetMiddleware<Unit>(maxCost = 1.0) }
        assertFailsWith<IllegalArgumentException> { budgetMiddleware<Unit>(maxTokens = 0) }
        assertFailsWith<IllegalArgumentException> {
            budgetMiddleware<Unit>(maxCost = -1.0, pricing = TokenPricing(1.0, 1.0))
        }
    }

    @Test
    fun `cancellation during the model call propagates and is not converted`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                delay(10_000)
                ModelResponse(Message.Assistant("late"), usage = null)
            }
            middleware { use(budgetMiddleware(maxTokens = 1)) }
        }
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
            try {
                agent.invoke("go")
            } catch (e: Throwable) {
                failure.complete(e)
                throw e
            }
        }
        delay(1_000)
        job.cancelAndJoin()
        assertIs<CancellationException>(failure.await())
    }

    @Test
    fun `two concurrent runs on one agent keep separate totals`() = runTest {
        val model = FakeModel { request ->
            delay(100)
            val task = request.messages.filterIsInstance<Message.User>().first().text
            val sawTool = request.messages.any { it is Message.ToolOutput }
            when {
                task == "big" -> ModelResponse(
                    Message.Assistant("", listOf(ToolCall("big_1", "lookup", city))),
                    Usage(50, 50),
                    FinishReason.ToolCalls,
                )
                sawTool -> ModelResponse(Message.Assistant("small done"), Usage(5, 5))
                else -> ModelResponse(
                    Message.Assistant("", listOf(ToolCall("small_1", "lookup", city))),
                    Usage(5, 5),
                    FinishReason.ToolCalls,
                )
            }
        }
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(100)
                    "pong"
                }
            }
            middleware { use(budgetMiddleware(maxTokens = 100)) }
        }
        val big = async { runCatching { agent.invoke("big") } }
        val small = async { agent.invoke("small") }
        val smallResult = small.await()
        val bigError = big.await().exceptionOrNull()
        assertEquals("small done", smallResult.text)
        assertEquals(Usage(10, 10), smallResult.usage)
        assertEquals(Usage(50, 50), assertIs<BudgetExceededException>(bigError).usage)
    }

    @Test
    fun `stream fails after tokens when the budget is crossed and emits no Completed`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(toolStep(Usage(10, 5), text = "Let me check."))
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 15)) }
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<BudgetExceededException> {
            agent.stream("go").collect { events += it }
        }
        assertEquals(listOf<AgentEvent>(AgentEvent.Token("Let me check.")), events)
    }

    @Test
    fun `hooks that rebuild messages and drop usage cannot reset the budget`() = runTest {
        var runs = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("ping"), FakeStep.toolCall("ping"),
                FakeStep.toolCall("ping"), FakeStep.reply("done"),
            )
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs++; "pong" } }
            middleware {
                beforeModel { state -> AgentState(state.messages.toList()) }
                afterModel { state -> AgentState(state.messages.toList()) }
                use(budgetMiddleware(maxTokens = 20))
                beforeModel { state -> AgentState(state.messages.toList()) }
                afterModel { state -> AgentState(state.messages.toList()) }
            }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertEquals(Usage(20, 10), error.usage)
        assertEquals(1, runs)
    }
}
