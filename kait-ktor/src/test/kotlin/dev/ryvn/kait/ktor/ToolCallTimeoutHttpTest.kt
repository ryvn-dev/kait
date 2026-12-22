@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class HttpPayment(val order: String)

/** What a client of the routes is told when a tool's handler ran past toolCallTimeout. */
class ToolCallTimeoutHttpTest {
    private fun agent(writes: Boolean) = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall("pay", buildJsonObject { put("order", "order-7") }), FakeStep.reply("done"))
        toolCallTimeout = 20.milliseconds
        throwOnToolError = true
        tools {
            if (writes) {
                writeTool<HttpPayment>(
                    "pay", "Pay an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.order}" },
                ) { _, _, _ ->
                    delay(1.seconds)
                    "paid"
                }
            } else {
                readTool<HttpPayment>("pay", "Look up a payment") { _ ->
                    delay(1.seconds)
                    "found"
                }
            }
        }
    }

    @Test
    fun `a write that ran past toolCallTimeout answers 409 unknown_outcome, never retryable`() = runTest {
        val unknown = assertFailsWith<UnknownToolOutcomeException> { agent(writes = true).invoke("Pay order 7") }
        assertIs<ToolTimeoutException>(unknown.cause)

        for (afterWrite in listOf(false, true)) {
            val (status, body) = kaitHttpError(unknown, afterWrite)
            assertEquals(409, status.value)
            assertEquals("unknown_outcome", body.error.type)
            assertEquals("KAIT-E123", body.error.code)
            assertEquals(false, body.error.retryable)
        }
    }

    @Test
    fun `a read that ran past toolCallTimeout answers 504 tool_timeout, retryable`() = runTest {
        val timeout = assertFailsWith<ToolTimeoutException> { agent(writes = false).invoke("Find payment 7") }

        val (status, body) = kaitHttpError(timeout)
        assertEquals(504, status.value)
        assertEquals("tool_timeout", body.error.type)
        assertEquals("KAIT-E113", body.error.code)
        assertEquals(true, body.error.retryable)
    }
}
