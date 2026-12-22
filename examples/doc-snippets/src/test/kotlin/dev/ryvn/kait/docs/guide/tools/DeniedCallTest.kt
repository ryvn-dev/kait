package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class CancelOrder(val orderId: String)

data class Shopper(val id: String)

class DeniedCallTest {
    @Test
    fun `an order of another customer is not cancelled`() = runBlocking {
        val owners = mapOf("o-1" to "ann")
        val cancelled = mutableListOf<String>()
        val agent = createAgent<Shopper> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("cancel_order", buildJsonObject { put("orderId", "o-1") }),
                FakeStep.reply("I may not cancel that order."),
            )
            tools {
                writeTool<CancelOrder>(
                    "cancel_order", "Cancel an order",
                    allow = { input, shopper ->
                        if (owners[input.orderId] == shopper.id) ToolDecision.Allow else ToolDecision.Deny("not your order")
                    },
                    idempotencyKey = { input, _ -> "cancel:${input.orderId}" },
                ) { input, _, _ ->
                    cancelled += input.orderId
                    "cancelled"
                }
            }
        }

        val finished = agent.stream("Cancel o-1", Shopper("bob")).toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertEquals("Error: tool call denied: not your order", finished.result)
        assertEquals(emptyList(), cancelled)
    }
}
