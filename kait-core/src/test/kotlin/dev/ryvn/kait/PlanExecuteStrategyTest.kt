package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class PlanExecuteStep(val action: String, val item: String)

@Serializable
private data class PlanExecutePlan(val steps: List<PlanExecuteStep>)

@Serializable
private data class PlanExecuteOrderInput(val item: String)

private data class PlanExecuteCaller(val canOrder: Boolean)

class PlanExecuteStrategyTest {

    private suspend fun planAndExecute(
        planner: Agent<PlanExecuteCaller>,
        executor: Agent<PlanExecuteCaller>,
        goal: String,
        caller: PlanExecuteCaller,
    ): Pair<String, Usage> {
        val planned = planner.invokeStructured<PlanExecutePlan>("Plan: $goal", caller)
        val plan = planned.value
        var usage = planned.usage
        val outcomes = mutableListOf<String>()
        for (step in plan.steps) {
            val result = executor.invoke("Do ${step.action} for ${step.item}", caller)
            usage += result.usage
            outcomes += result.text
        }
        return outcomes.joinToString("; ") to usage
    }

    private fun planner(vararg replies: String): Agent<PlanExecuteCaller> = createAgent<PlanExecuteCaller> {
        model = FakeModel.scripted(*replies)
    }

    private fun executor(
        model: FakeModel,
        executed: MutableList<String>,
        maxTokens: Int? = null,
    ): Agent<PlanExecuteCaller> = createAgent<PlanExecuteCaller> {
        this.model = model
        tools {
            writeTool<PlanExecuteOrderInput>(
                "create_order",
                "Create an order",
                allow = { _, caller ->
                    if (caller.canOrder) ToolDecision.Allow
                    else ToolDecision.Deny("caller may not order")
                },
            ) { input -> executed += input.item; "ordered ${input.item}" }
        }
        if (maxTokens != null) {
            middleware { use(budgetMiddleware(maxTokens = maxTokens)) }
        }
    }

    @Test
    fun `plan then execute runs gated write tool per step`() = runTest {
        val executed = mutableListOf<String>()
        val planner = planner(
            """{"steps":[{"action":"order","item":"chicken"}]}""",
        )
        val executor = executor(
            FakeModel.ofSteps(
                FakeStep.toolCall("create_order", buildJsonObject { put("item", "chicken") }),
                FakeStep.reply("ordered chicken"),
            ),
            executed,
        )
        val (answer, usage) = planAndExecute(planner, executor, "restock", PlanExecuteCaller(true))
        assertEquals("ordered chicken", answer)
        assertEquals(listOf("chicken"), executed)
        assertEquals(Usage(30, 15), usage)
    }

    @Test
    fun `denied write never executes and strategy replans in plain kotlin`() = runTest {
        val executed = mutableListOf<String>()
        val plannerModel = FakeModel.scripted(
            """{"steps":[{"action":"order","item":"chicken"}]}""",
            """{"steps":[]}""",
        )
        val planner = createAgent<PlanExecuteCaller> { model = plannerModel }
        val executorModel = FakeModel.ofSteps(
            FakeStep.toolCall("create_order", buildJsonObject { put("item", "chicken") }),
            FakeStep.reply("cannot order"),
        )
        val executor = executor(executorModel, executed)
        val caller = PlanExecuteCaller(false)
        val (first, _) = planAndExecute(planner, executor, "restock", caller)
        assertEquals("cannot order", first)
        assertTrue(executed.isEmpty())
        val (second, _) = planAndExecute(planner, executor, "restock without ordering", caller)
        assertEquals("", second)
        assertTrue(executed.isEmpty())
        assertEquals(2, plannerModel.requests.size)
        assertEquals(2, executorModel.requests.size)
    }

    @Test
    fun `budget is per invoke so strategy total can exceed one invoke limit`() = runTest {
        val executed = mutableListOf<String>()
        val planner = planner(
            """{"steps":[{"action":"order","item":"a"},{"action":"order","item":"b"}]}""",
        )
        val executor = executor(
            FakeModel.ofSteps(
                FakeStep.ToolCallStep(
                    "create_order",
                    buildJsonObject { put("item", "a") },
                    usage = Usage(10, 5),
                ),
                FakeStep.Reply("ordered a", usage = Usage(10, 5)),
                FakeStep.ToolCallStep(
                    "create_order",
                    buildJsonObject { put("item", "b") },
                    usage = Usage(10, 5),
                ),
                FakeStep.Reply("ordered b", usage = Usage(10, 5)),
            ),
            executed,
            maxTokens = 40,
        )
        val (_, usage) = planAndExecute(planner, executor, "restock", PlanExecuteCaller(true))
        assertEquals(listOf("a", "b"), executed)
        assertEquals(Usage(50, 25), usage)
        assertEquals(75, usage.totalTokens)
    }

    @Test
    fun `cancelling the strategy cancels the running tool`() = runTest {
        val started = CompletableDeferred<Unit>()
        var completed = false
        val executor = createAgent<PlanExecuteCaller> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("create_order", buildJsonObject { put("item", "a") }),
                FakeStep.reply("unreachable"),
            )
            tools {
                writeTool<PlanExecuteOrderInput>(
                    "create_order",
                    "Create an order",
                    allow = { _, _ -> ToolDecision.Allow },
                ) {
                    started.complete(Unit)
                    delay(10_000)
                    completed = true
                    "ordered"
                }
            }
        }
        val planner = planner("""{"steps":[{"action":"order","item":"a"}]}""")
        val job = async { planAndExecute(planner, executor, "restock", PlanExecuteCaller(true)) }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertFalse(completed)
    }
}
