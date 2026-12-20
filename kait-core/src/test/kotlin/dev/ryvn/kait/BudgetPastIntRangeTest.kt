package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
private data class PastIntQuery(val q: String = "")

class BudgetPastIntRangeTest {

    private val pricing = TokenPricing(inputPerMillionTokens = 0.15, outputPerMillionTokens = 0.6)

    @Test
    fun `withBudget maxCost refuses the call once the scope passed 2^31 input tokens`() = runBlocking {
        val model = FakeModel(List(4) { FakeStep.Reply("ok", usage = Usage(1_500_000_000, 1)) })
        val agent = createAgent { this.model = model; maxRetries = 0 }
        val outcomes = mutableListOf<String>()
        val refusals = mutableListOf<BudgetExceededException>()
        withBudget(maxCost = 400.0, pricing = pricing) {
            repeat(4) {
                outcomes += try {
                    agent.invoke("hi").text
                } catch (e: BudgetExceededException) {
                    refusals += e
                    "budget"
                }
            }
        }
        assertEquals(listOf("ok", "ok", "budget", "budget"), outcomes)
        assertEquals(2, model.requests.size)
        assertEquals(450.0000012, refusals.first().cost!!, absoluteTolerance = 1e-6)
        assertEquals(Usage(Int.MAX_VALUE, 2), refusals.first().usage)
    }

    @Test
    fun `withBudget maxTokens refuses the call once the scope total passed Int MAX_VALUE`() = runBlocking {
        val model = FakeModel(List(3) { FakeStep.Reply("ok", usage = Usage(1_200_000_000, 1_000_000_000)) })
        val agent = createAgent { this.model = model; maxRetries = 0 }
        val error = assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 2_000_000_000) {
                repeat(3) { agent.invoke("hi") }
            }
        }
        assertEquals(1, model.requests.size)
        assertEquals(Usage(1_200_000_000, 1_000_000_000), error.usage)
        assertEquals(2_000_000_000, error.maxTokens)
    }

    @Test
    fun `budgetMiddleware maxCost counts a run past 2^31 input tokens at its real cost`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", usage = Usage(1_500_000_000, 1)),
            FakeStep.ToolCallStep(name = "lookup", usage = Usage(1_500_000_000, 1)),
            FakeStep.ToolCallStep(name = "lookup", usage = Usage(1_500_000_000, 1)),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools { readTool<PastIntQuery>("lookup", "Look something up") { "found" } }
            middleware { use(budgetMiddleware(maxCost = 400.0, pricing = pricing)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertEquals(2, model.requests.size)
        assertEquals(450.0000012, error.cost!!, absoluteTolerance = 1e-6)
        assertEquals(Usage(Int.MAX_VALUE, 2), error.usage)
    }

    @Test
    fun `budgetMiddleware maxTokens trips when one run's total passes Int MAX_VALUE`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", usage = Usage(1_200_000_000, 1_000_000_000)),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools { readTool<PastIntQuery>("lookup", "Look something up") { "found" } }
            middleware { use(budgetMiddleware(maxTokens = 2_000_000_000)) }
        }
        val error = assertFailsWith<BudgetExceededException> { agent.invoke("go") }
        assertEquals(1, model.requests.size)
        assertEquals(Int.MAX_VALUE, error.usage.totalTokens)
    }

    @Test
    fun `a run's reported usage saturates at Int MAX_VALUE instead of wrapping negative`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", usage = Usage(1_500_000_000, 1)),
            FakeStep.Reply("done", usage = Usage(1_500_000_000, 1)),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools { readTool<PastIntQuery>("lookup", "Look something up") { "found" } }
        }
        val result = agent.invoke("go")
        assertEquals(Usage(Int.MAX_VALUE, 2), result.usage)
        assertEquals(Int.MAX_VALUE, result.usage.totalTokens)
    }
}
