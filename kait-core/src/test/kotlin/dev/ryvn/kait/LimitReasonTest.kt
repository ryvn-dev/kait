@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private class Nothing7

/** `because` of a tool call limit and of a budget: in the error of the call that was stopped, and in the manifest. */
class LimitReasonTest {
    private val why = "One refund a turn: finance checks the rest by hand."
    private val prices = TokenPricing(inputPerMillionTokens = 1_000_000.0, outputPerMillionTokens = 0.0)

    /** Each limit with [because], by the names the manifest gives it. */
    private fun limits(because: String?): Map<List<String>, AgentMiddleware<Unit>> = mapOf(
        listOf("toolCalls:refund#1") to toolCallLimitMiddleware("refund", maxToolCalls = 1, because = because),
        listOf("budgetTokens#1", "budgetCost#1") to budgetMiddleware(maxTokens = 20, maxCost = 15.0, pricing = prices, because = because),
        listOf("budgetTotalTokens#1") to budgetMiddleware(maxTokens = 20, key = { "tokens/acme" }, because = because),
    )

    private fun agent(limit: AgentMiddleware<Unit>, store: ExecutionStore): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(*Array(3) { FakeStep.toolCall("refund", JsonObject(emptyMap())) })
        executionStore = store
        tools { readTool<Nothing7>("refund", "Refunds") { _ -> "refunded" } }
        middleware { use(limit) }
    }

    /** The reason of every declared limit that has one, by the limit's name. */
    private fun reasons(manifest: JsonObject): Map<String, String> =
        manifest.getValue("limits").jsonObject.getValue("declared").jsonArray.map { it.jsonObject }
            .filter { "because" in it }
            .associate { it.getValue("name").jsonPrimitive.content to it.getValue("because").jsonPrimitive.content }

    @Test
    fun `the error of a reached limit ends with its reason, and the manifest and the stored configuration hold it`() = runTest {
        for ((names, limit) in limits(why)) {
            val store = InMemoryExecutionStore()
            val agent = agent(limit, store)
            val stopped = assertIs<KaitException>(assertFails { agent.start("go", "r1", owner = null) })
            assertEquals(RunOutcome.BudgetExceeded, stopped.outcome)
            assertTrue(stopped.message!!.endsWith(". The limit says: $why"), stopped.message)
            for (manifest in listOf(agent.manifest(), store.runConfigurations("r1").single()!!)) {
                assertEquals(names.associateWith { why }, reasons(manifest))
            }
        }
    }

    @Test
    fun `a limit without a reason, or with a blank one, reads as it did`() = runTest {
        val without = listOf<AgentMiddleware<Unit>>(
            toolCallLimitMiddleware("refund", 1),
            budgetMiddleware(maxTokens = 20, maxCost = 15.0, pricing = prices),
            budgetMiddleware(maxTokens = 20L, key = { "tokens/acme" }),
        )
        suspend fun message(limit: AgentMiddleware<Unit>) = assertFails { agent(limit, InMemoryExecutionStore()).start("go", "r1", owner = null) }.message!!
        for ((index, plain) in without.withIndex()) {
            for (because in listOf(null, " ")) {
                val limit = limits(because).values.elementAt(index)
                assertEquals(message(plain), message(limit))
                assertEquals(agent(plain, InMemoryExecutionStore()).manifest(), agent(limit, InMemoryExecutionStore()).manifest())
            }
            assertTrue("The limit says" !in message(plain))
        }
    }

    @Test
    fun `a budget error keeps its numbers with a reason`() {
        val plain = BudgetExceededException(Usage(20, 1), 20.0, maxTokens = 20, maxCost = 15.0)
        val stated = plain.withReason(why)
        assertEquals(plain.message + " The limit says: $why", stated.message)
        assertEquals(listOf(plain.usage, plain.cost, plain.maxTokens, plain.maxCost), listOf(stated.usage, stated.cost, stated.maxTokens, stated.maxCost))
    }
}
