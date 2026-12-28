@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.errors

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class Order(val id: String)

class CompletedToolCallsDocTest {
    private fun agent(tool: String) = createAgent {
        model = FakeModel.ofSteps(*Array(2) { FakeStep.toolCall(tool, buildJsonObject { put("id", "7") }) })
        maxSteps = 2
        tools {
            readTool<Order>("find_order", "Find an order") { "order 7" }
            writeTool<Order>(
                "refund", "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { order, _ -> "refund:${order.id}" },
            ) { _, _, _ -> throw IllegalStateException("the connection dropped") }
        }
    }

    @Test
    fun `the step limit snippet asks the other system also after a write whose outcome is unknown`() = runTest {
        assertEquals(
            "Stopped at the step limit after [refund]. Ask the payment system what it did before you ask again.",
            askOrReport(agent("refund")),
        )
        assertTrue(askOrReport(agent("find_order")).startsWith("Stopped at the step limit. No write tool is named"))
    }

    @Test
    fun `the snippet about every write says refunded only when the refund went through`() = runTest {
        fun desk(refund: () -> String) = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("refund", buildJsonObject { put("id", "7") }), FakeStep.reply("Done."))
            tools {
                writeTool<Order>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { order, _ -> "refund:${order.id}" },
                ) { _, _, _ -> refund() }
            }
        }

        assertEquals("Refunded.", refundOrAsk(desk { "refunded" }))
        assertEquals("Not sure: refund Failed", refundOrAsk(desk { throw ToolException("refund", "The order is closed.") }))
    }

    @Test
    fun `the snippet about a key finds how its write ended in the store`() = runTest {
        val store = InMemoryExecutionStore()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("refund", buildJsonObject { put("id", "7") }), FakeStep.reply("Done."))
            executionStore = store
            tools {
                writeTool<Order>(
                    "refund", "Refund an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { order, _ -> "refund:${order.id}" },
                ) { _, _, _ -> "refunded" }
            }
        }
        agent.start("Refund order 7", runId = "r1", owner = null)

        assertEquals(listOf(ToolCallOutcome.Completed), whatHappenedTo(store, "refund:7"))
        assertEquals(emptyList(), whatHappenedTo(store, "refund:8"))
    }
}
