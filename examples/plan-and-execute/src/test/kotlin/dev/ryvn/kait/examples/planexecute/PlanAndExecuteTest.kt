package dev.ryvn.kait.examples.planexecute

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Usage
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PlanAndExecuteTest {

    private val shopper = Shopper(requestId = "restock-1", canOrder = true, maxQuantity = 20)

    private fun order(item: String, quantity: Int) =
        FakeStep.toolCall("place_order", buildJsonObject { put("item", item); put("quantity", quantity) })

    private fun check(item: String) = FakeStep.toolCall("check_stock", buildJsonObject { put("item", item) })

    private fun FakeModel.toolResults(): List<String> =
        requests.flatMap { it.messages }.filterIsInstance<Message.ToolOutput>().distinctBy { it.toolCallId }.map { it.text }

    @Test
    fun `plan then execute every step and report the total usage`() = runTest {
        val store = Store(mapOf("chicken" to 2, "rice" to 40))
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"steps":["Order 10 chicken","Check rice stock"]}"""),
            order("chicken", 10),
            FakeStep.reply("""{"done":true,"summary":"Ordered 10 chicken."}"""),
            check("rice"),
            FakeStep.reply("""{"done":true,"summary":"40 units of rice in stock."}"""),
        )

        val result = planAndExecute(planner(model), executor(model, store), "Stock up for Friday", shopper)

        assertTrue(result.completed)
        assertEquals(listOf("Order 10 chicken", "Check rice stock"), result.steps.map { it.step })
        assertEquals(0, result.replans)
        assertEquals(Usage(50, 25), result.usage)
        assertEquals(listOf(Order("chicken", 10)), store.orders)
        assertEquals(12, store.unitsOf("chicken"))
        assertTrue("40 units of rice in stock" in model.toolResults())
    }

    @Test
    fun `a denied order is never placed and the model is told why`() = runTest {
        val store = Store(mapOf("chicken" to 2))
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"steps":["Order 10 chicken"]}"""),
            order("chicken", 10),
            FakeStep.reply("""{"done":false,"summary":"I may not place orders."}"""),
        )

        val result = planAndExecute(
            planner(model),
            executor(model, store),
            "Stock up for Friday",
            Shopper(requestId = "restock-1", canOrder = false, maxQuantity = 20),
            maxReplans = 0,
        )

        assertFalse(result.completed)
        assertTrue(store.orders.isEmpty())
        assertEquals(2, store.unitsOf("chicken"))
        assertEquals(listOf("Error: tool call denied: this shopper may not place orders"), model.toolResults())
    }

    @Test
    fun `replanning stops after maxReplans`() = runTest {
        val store = Store(mapOf("chicken" to 2))
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"steps":["Order 50 chicken"]}"""),
            order("chicken", 50),
            FakeStep.reply("""{"done":false,"summary":"Denied: too many."}"""),
            FakeStep.reply("""{"steps":["Order 30 chicken"]}"""),
            order("chicken", 30),
            FakeStep.reply("""{"done":false,"summary":"Denied again."}"""),
        )

        val result = planAndExecute(planner(model), executor(model, store), "Stock up", shopper, maxReplans = 1)

        assertFalse(result.completed)
        assertEquals(1, result.replans)
        assertEquals(listOf("Order 50 chicken", "Order 30 chicken"), result.steps.map { it.step })
        assertEquals(6, model.requests.size)
        assertTrue(store.orders.isEmpty())
        val replan = model.requests[3].messages.last() as Message.User
        assertTrue("Order 50 chicken: Denied: too many." in replan.text, replan.text)
    }

    @Test
    fun `the shared budget stops the run across planner and executor calls`() = runTest {
        val store = Store(mapOf("chicken" to 2, "rice" to 40))
        val model = FakeModel.ofSteps(
            FakeStep.reply("""{"steps":["Check rice stock","Order 10 chicken"]}"""),
            check("rice"),
            FakeStep.reply("""{"done":true,"summary":"40 units of rice in stock."}"""),
            order("chicken", 10),
            FakeStep.reply("""{"done":true,"summary":"Ordered 10 chicken."}"""),
        )

        assertFailsWith<BudgetExceededException> {
            planAndExecute(planner(model), executor(model, store), "Stock up", shopper, maxTokens = 40)
        }

        assertEquals(3, model.requests.size)
        assertTrue(store.orders.isEmpty())
    }

    @Test
    fun `cancelling the caller stops the run and nothing is ordered`() = runTest {
        val store = Store(mapOf("chicken" to 2))
        val executorCalled = CompletableDeferred<Unit>()
        val model = FakeModel { request ->
            if (request.tools.isEmpty()) {
                ModelResponse(Message.Assistant("""{"steps":["Order 10 chicken"]}"""), Usage(10, 5))
            } else {
                executorCalled.complete(Unit)
                awaitCancellation()
            }
        }

        val run = async { planAndExecute(planner(model), executor(model, store), "Stock up", shopper) }
        executorCalled.await()
        run.cancel()

        assertFailsWith<CancellationException> { run.await() }
        assertEquals(2, model.requests.size)
        assertTrue(store.orders.isEmpty())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `one strategy timeout covers planning and every step together`() = runTest {
        val store = Store(mapOf("chicken" to 2, "rice" to 40))
        val replies = ArrayDeque(
            listOf(
                """{"steps":["Order 10 chicken","Check rice stock"]}""",
                """{"done":true,"summary":"Ordered 10 chicken."}""",
                """{"done":true,"summary":"40 units of rice in stock."}""",
            ),
        )
        val model = FakeModel {
            delay(40.seconds)
            ModelResponse(Message.Assistant(replies.removeFirst()), Usage(10, 5))
        }

        assertFailsWith<KaitTimeoutException> {
            planAndExecute(
                planner(model),
                executor(model, store),
                "Stock up for Friday",
                shopper,
                timeout = 90.seconds,
            )
        }

        assertEquals(90_000, testScheduler.currentTime)
        assertEquals(3, model.requests.size)
        assertTrue(store.orders.isEmpty())
    }
}
