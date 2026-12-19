package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SharedBudgetTest {

    @Test
    fun scopedBudgetStopsSecondInvokeAtCeiling() = runTest {
        val model = FakeModel.scripted("one", "two", "three")
        val agent = createAgent { this.model = model }
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 30) {
                agent.invoke("a")
                agent.invoke("b")
                agent.invoke("c")
            }
        }
        assertEquals(2, model.requests.size)
    }

    @Test
    fun scopedBudgetIsSharedByParallelChildrenAndNestedScopesCompose() = runTest {
        val model = FakeModel.scripted("one", "two", "three", "four")
        val agent = createAgent { this.model = model }
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 30) {
                coroutineScope {
                    listOf(async { agent.invoke("a") }, async { agent.invoke("b") }).awaitAll()
                }
                withBudget(maxTokens = 1_000) { agent.invoke("c") }
            }
        }
        assertEquals(2, model.requests.size)
    }

    @Test
    fun scopedBudgetComposesWithPerInvokeBudget() = runTest {
        val model = FakeModel(
            listOf(
                FakeStep.ToolCallStep(name = "lookup", id = "c1"),
                FakeStep.Reply("two"),
            ),
        )
        val agent = createAgent {
            this.model = model
            tools { readTool<ResultAnswer>("lookup", "Lookup") { "pong" } }
            middleware { use(budgetMiddleware(maxTokens = 15)) }
        }
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 1_000) { agent.invoke("a") }
        }
        assertEquals(1, model.requests.size)
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun runBudgetChargesEveryEnclosingScopeAndChecksOnlyInsideOne() = runTest {
        RunBudget.charge(Usage(1_000, 1_000))
        RunBudget.check()
        withBudget(maxTokens = 100) {
            withBudget(maxTokens = 1_000) {
                RunBudget.check()
                RunBudget.charge(Usage(60, 40))
                val error = assertFailsWith<BudgetExceededException> { RunBudget.check() }
                assertEquals(100, error.maxTokens)
            }
        }
    }
}
