package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ZeroReportedOutputBudgetTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun zeroUsageToolModel(): FakeModel {
        var calls = 0
        return FakeModel {
            calls++
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("call_$calls", "lookup", city))),
                usage = Usage(0, 0),
                finishReason = FinishReason.ToolCalls,
            )
        }
    }

    private val estimatedCallOutput = TokenEstimator.Approximate.estimate(
        listOf(Message.Assistant("", listOf(ToolCall("call_1", "lookup", city)))),
    )

    @Test
    fun `zero reported output with tool calls is estimated so the budget trips`() = runTest {
        val model = zeroUsageToolModel()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 10)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertEquals(2, model.requests.size)
        assertEquals(Usage(0, 2 * estimatedCallOutput), error.usage)
    }

    @Test
    fun `zero reported output on a stream is estimated so the budget trips`() = runTest {
        val model = zeroUsageToolModel()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 10)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.stream("go").collect() }
        assertEquals(2, model.requests.size)
        assertEquals(Usage(0, 2 * estimatedCallOutput), error.usage)
    }

    @Test
    fun `zero reported output with text is estimated under a shared budget`() = runTest {
        val model = FakeModel { ModelResponse(Message.Assistant("x".repeat(40)), Usage(0, 0), FinishReason.Stop) }
        val agent = createAgent { this.model = model }
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 15) {
                agent.invoke("a")
                agent.invoke("b")
                agent.invoke("c")
            }
        }
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `reported counts stay as reported when output is non-zero or the reply is empty`() = runTest {
        val agent = createAgent {
            model = FakeModel { request ->
                val empty = (request.messages.last() as Message.User).text == "empty"
                ModelResponse(
                    Message.Assistant(if (empty) "" else "Done."),
                    if (empty) Usage(3, 0) else Usage(3, 1),
                    FinishReason.Stop,
                )
            }
            middleware { use(budgetMiddleware(maxTokens = 1_000)) }
        }
        assertEquals(Usage(3, 1), agent.invoke("text").usage)
        assertEquals(Usage(3, 0), agent.invoke("empty").usage)
    }
}
