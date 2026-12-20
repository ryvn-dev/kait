@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class StrategyWriteInput(val id: String)

class ManagedStrategyOperationsTest {

    private fun tenTokenModel() = FakeModel { _ ->
        ModelResponse(Message.Assistant("step"), Usage(10, 10), FinishReason.Stop)
    }

    @Test
    fun `a plain suspend strategy calling the managed model and tools stays under budget, gate, deadline and trace`() = runTest {
        val model = tenTokenModel()
        var executions = 0
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<StrategyWriteInput>(
                    "write", "write",
                    allow = { _, _ -> ToolDecision.Deny("no") },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    executions++
                    "done"
                }
            }
        }
        withBudget(maxTokens = 25) {
            agent.runScope {
                val managed = this
                managed.model.ask("one")
                managed.model.ask("two")
                assertFailsWith<BudgetExceededException> { managed.model.ask("three") }
                assertEquals(2, model.requests.size)
                val denied = tools.call(ToolCall("w1", "write", buildJsonObject { put("id", "1") }), step = 2, index = 0)
                assertEquals(ToolCallOutcome.Rejected, denied.outcome)
                withDeadline(5.seconds) { assertEquals(0, executions) }
            }
        }
        assertEquals(0, executions)
    }

    @Test
    fun `budget middleware caps model calls made through the run scope like the loop`() = runTest {
        val fake = tenTokenModel()
        val agent = createAgent {
            model = fake
            middleware { use(budgetMiddleware(maxTokens = 30)) }
        }
        agent.runScope {
            model.ask("one")
            model.ask("two")
            assertFailsWith<BudgetExceededException> { model.ask("three") }
        }
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun `budget middleware stops a scope whose model call asks for tools past the budget`() = runTest {
        val fake = FakeModel { _ ->
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("w1", "write", buildJsonObject { put("id", "1") }))),
                Usage(10, 10),
                FinishReason.ToolCalls,
            )
        }
        val agent = createAgent {
            model = fake
            middleware { use(budgetMiddleware(maxTokens = 15)) }
        }
        assertFailsWith<BudgetExceededException> { agent.runScope { model.ask("one") } }
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `current behaviour - a model call made directly by a strategy is not charged to withBudget`() = runTest {
        val model = tenTokenModel()
        val request = ModelRequest(model, listOf(Message.User("go")))
        withBudget(maxTokens = 25) {
            repeat(3) { model.complete(request) }
        }
        assertEquals(3, model.requests.size)
    }
}
