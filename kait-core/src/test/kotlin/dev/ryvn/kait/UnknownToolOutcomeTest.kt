package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class UnknownOutcomeInput(val hotelId: String)

class UnknownToolOutcomeTest {
    @Test
    fun `write handler reporting unknown outcome is not presented as retryable failure`() = runTest {
        var executions = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "h1") }),
            FakeStep.reply("I cannot confirm the booking yet."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<UnknownOutcomeInput>(
                    "create_booking", "Create booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> "intent-1" },
                ) { _, _, key ->
                    executions++
                    throw UnknownToolOutcomeException("create_booking", key)
                }
            }
        }
        val result = agent.invoke("book")
        assertEquals(1, executions)
        val toolResult = model.requests.last().messages
            .filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolResult.text.contains("outcome is unknown"))
        assertTrue(toolResult.text.contains("Do not retry under a new identity"))
        assertTrue(result.text.contains("cannot confirm"))
    }

    @Test
    fun `write timeout becomes unknown outcome`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "h1") }),
            FakeStep.reply("unknown"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<UnknownOutcomeInput>(
                    "create_booking", "Create booking",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> "intent-2" },
                ) { _, _, _ ->
                    withTimeout(1.milliseconds) {
                        kotlinx.coroutines.delay(100)
                        "booked"
                    }
                }
            }
        }
        agent.invoke("book")
        val toolResult = model.requests.last().messages
            .filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolResult.text.contains("intent-2"))
        assertTrue(toolResult.text.contains("outcome is unknown"))
    }

    @Test
    fun `unknown outcome exception carries stable code`() {
        val error = UnknownToolOutcomeException("create_booking", "intent-1")
        assertEquals("KAIT-E123", error.code)
        assertEquals(RunOutcome.UnknownOutcome, error.outcome)
    }
}
