package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RepeatedRunTest {
    private val cancelled = mutableListOf<String>()
    private val unavailable = FakeStep.error(ProviderException(503, "unavailable"))

    private fun agent(vararg steps: FakeStep) = createAgent {
        model = FakeModel.ofSteps(*steps)
        maxRetries = 0
        tools {
            writeTool<CancelOrder>(
                "cancel_order", "Cancel an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "cancel:${input.orderId}" },
            ) { input, _, _ ->
                cancelled += input.orderId
                "cancelled"
            }
        }
    }

    @Test
    fun `a run that failed before any write is repeated`() = runBlocking {
        assertEquals("Hello.", answerWithOneRepeat(agent(unavailable, FakeStep.reply("Hello.")), "Hi"))
        assertEquals(emptyList(), cancelled)
    }

    @Test
    fun `a run that failed after a write was called is not repeated`() {
        runBlocking {
            val agent = agent(
                FakeStep.toolCall("cancel_order", buildJsonObject { put("orderId", "o-1") }), unavailable, FakeStep.reply("Done."),
            )

            val refused = assertFailsWith<IllegalStateException> { answerWithOneRepeat(agent, "Cancel o-1") }

            assertEquals("Not repeated, it called [cancel_order (cancel:o-1)]: ask that system first.", refused.message)
            assertEquals(listOf("o-1"), cancelled)
        }
    }
}
