package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@Serializable
private data class TransferInput(val amount: Int)

class UnknownWriteOutcomeTest {

    /** The external system applies the transfer, then the response read times out. */
    private fun transferAgent(landed: AtomicInteger, retry: ToolRetryPolicy) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        tools {
            writeTool<TransferInput>(
                "transfer",
                "Transfer money",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "transfer-1" },
                retry = retry,
            ) { _ ->
                landed.incrementAndGet()
                throw SocketTimeoutException("Read timed out")
            }
        }
    }

    private suspend fun transferOutcome(landed: AtomicInteger): ToolCallOutcome =
        transferAgent(landed, ToolRetryPolicy.Never).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome

    @Test
    fun `a write whose response timed out after it landed is reported as unknown, not as failed`() = runTest {
        // The decided outcome is Unknown; Failed claims the transfer did not happen, and it did.
        val landed = AtomicInteger()
        val outcome = transferOutcome(landed)
        assertEquals(1, landed.get())
        assertNotEquals(ToolCallOutcome.Failed, outcome)
        assertNotEquals(ToolCallOutcome.Completed, outcome)
    }

    @Test
    fun `a transient retry policy does not resend a write whose outcome is unknown`() = runTest {
        // Today ToolRetryAndRefusalTest pins the opposite: a lost response is retried with the same key.
        val landed = AtomicInteger()
        transferAgent(landed, ToolRetryPolicy.Transient(maxAttempts = 3)).invoke("pay")
        assertEquals(1, landed.get())
    }

    @Test
    fun `a write whose response timed out is reported as Unknown`() = runTest {
        val landed = AtomicInteger()
        assertEquals(ToolCallOutcome.Unknown, transferOutcome(landed))
        assertEquals(1, landed.get())
    }

    @Test
    fun `an unexpected exception from a started write is unknown and not retried`() = runTest {
        val landed = AtomicInteger()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<TransferInput>(
                    "transfer", "Transfer money",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> "transfer-1" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3),
                ) { _ ->
                    landed.incrementAndGet()
                    throw IllegalStateException("connection reset after commit")
                }
            }
        }
        val outcome = agent.stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals(1, landed.get())
    }

    @Test
    fun `a ToolException from a write means nothing happened and is failed`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<TransferInput>(
                    "transfer", "Transfer money",
                    allow = { _, _ -> ToolDecision.Allow },
                ) { _ -> throw ToolException("transfer", "insufficient funds; nothing was transferred") }
            }
        }
        val outcome = agent.stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(ToolCallOutcome.Failed, outcome)
    }
}
