@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * What the model reads for a write that started and has no recorded result: that no result was recorded and the write may
 * have taken effect, never that it did not happen and never that it should be tried again.
 */
class WriteResultTextTest {
    private val alice = Customer("alice")

    /** What a handler that started does instead of returning. */
    private val ends: Map<String, suspend () -> String> = mapOf(
        "an exception" to { throw IOException("reset by db-7") },
        "a time limit of its own" to { withTimeout(5.milliseconds) { delay(1.minutes) }; "late" },
        "a cancelled job of its own" to { throw CancellationException("the client was closed") },
        "a tool timeout it throws" to { throw ToolTimeoutException("pay", 5.milliseconds) },
        "an unknown outcome it throws" to { throw UnknownToolOutcomeException("pay", "pay-1") },
        "the tool's timeout" to { delay(1.minutes); "late" },
    )

    private fun agent(script: TurnScript, end: suspend () -> String, turn: Boolean): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        if (turn) executionStore = InMemoryExecutionStore()
        tools {
            writeTool<TurnNote>(
                "pay", "Pay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "pay-1" }, timeout = 200.milliseconds,
            ) { _, _, _ -> end() }
        }
    }

    private val call = ToolCall("c1", "pay", note("c1", "x").arguments)

    private fun saysOnlyWhatIsKnown(text: String, name: String) {
        assertTrue("may have taken effect" in text, "$name: $text")
        for (claim in listOf("not completed", "did not run", "not executed", "nothing", "try again", "Try another way", "then retry", "Retry with", "call it again")) {
            assertFalse(claim in text, "$name says '$claim': $text")
        }
        assertFalse("db-7" in text, "$name: $text")
    }

    @Test
    fun `a started write without a result says only that it may have taken effect and what to do next`() = runBlocking {
        for ((name, end) in ends) for (turn in listOf(false, true)) {
            val script = TurnScript(calls(call))
            val agent = agent(script, end, turn)

            runCatching { if (turn) agent.start("Pay", alice, "r1", owner = null) else agent.invoke("Pay", alice) }

            val read = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
            assertTrue(read.isError, name)
            assertEquals(TOLD_UNKNOWN, read.text, "$name, turn=$turn")
            saysOnlyWhatIsKnown(read.text, "$name, turn=$turn")
        }
    }

    @Test
    fun `the exception tells a developer the key, and what it tells a model has neither the key nor the code`() {
        val unknown = UnknownToolOutcomeException("pay", "pay-1")
        val text = unknown.message!!

        assertTrue("No result was recorded for this tool call" in text && "unknown" in text && "pay-1" in text, text)
        saysOnlyWhatIsKnown(text, "default")
        assertEquals(TOLD_UNKNOWN, "Error: ${unknown.forTheModel}")
        assertEquals(TOLD_UNKNOWN, "Error: ${UnknownToolOutcomeException("pay", "pay-1", "The bank said 'db-7'.").forTheModel}")
    }

    @Test
    fun `a read that failed may still be asked for again`() = runBlocking {
        val script = TurnScript(calls(ToolCall("c1", "look", call.arguments)))
        createAgent<Customer> {
            model = script.model()
            tools { readTool<TurnNote>("look", "Look", timeout = 5.milliseconds) { _ -> delay(1.minutes); "late" } }
        }.invoke("Look", alice)

        val read = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
        assertTrue("timed out" in read && "Call it again with arguments that make it do less, such as a smaller range: the same request is likely to time out again." in read, read)
    }

    /** Answers for a tool call whose start could not be stored. */
    private class Hiding : AgentMiddleware<Customer> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Customer,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = try {
            handler(request)
        } catch (e: StoreConnectionException) {
            ToolResult(request.call.id, "the desk does not answer")
        }
    }

    @Test
    fun `an edited call whose start failed is not said to have run with the approver's arguments`() = runBlocking {
        val store = InMemoryExecutionStore()
        val failing = object : RunLeases by store {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                throw StoreConnectionException(runId, null, "the database went away", IOException("reset"))
        }
        val desk = TurnDesk()
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, editable = true).start("Book it", alice, "r1", owner = aliceOwner),
        )
        val decision = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200))

        desk.agent(script.model(), failing, editable = true, use = listOf(Hiding())).resume("r1", alice, aliceOwner, decision)

        val read = script.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
        assertEquals("the desk does not answer", read)
        assertEquals(emptyList(), desk.ops)
    }
}
