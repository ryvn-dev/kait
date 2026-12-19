package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals

class ManagedStrategyOperationsTest {

    private fun tenTokenModel() = FakeModel { _ ->
        ModelResponse(Message.Assistant("step"), Usage(10, 10), FinishReason.Stop)
    }

    @Test
    @Ignore("No managed run scope exists yet that lets a plain suspend strategy call the model and tools under the run's budget, gate, deadline and trace.")
    fun `a plain suspend strategy calling the managed model and tools stays under budget, gate, deadline and trace`() = runTest {
        // Given a strategy written as a plain suspend function (no createAgent loop, no strategy base class)
        //   that receives the run's managed scope,
        //   a model reporting 10 input and 10 output tokens per call,
        //   a write tool whose allow check denies the caller,
        //   a run deadline of 5 seconds, and withBudget(maxTokens = 25) around the run.
        // When the strategy calls the managed model three times, then calls the denied write tool,
        //   then waits on a model call that never returns.
        // Then the third model call is refused with BudgetExceededException before it reaches the provider,
        //   the denied write never executes and the strategy sees the denial,
        //   the hung call ends with KaitTimeoutException at the run deadline (not a fresh per-call allowance),
        //   and every model and tool operation carries the same run id.
        val model = tenTokenModel()
        missingRuntime("a run scope exposing the managed model and tools to a plain suspend strategy")
        assertEquals(2, model.requests.size)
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
