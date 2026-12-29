@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class OrderLookup(val id: String)

class ToolOwnCancellationTest {
    private val arguments = buildJsonObject { put("id", "o-1") }

    private fun agent(
        runs: AtomicInteger = AtomicInteger(),
        throwOnToolError: Boolean = false,
        started: CompletableDeferred<Unit>? = null,
        steps: List<FakeStep> = emptyList(),
    ) = createAgent {
        model = FakeModel(steps.ifEmpty { listOf(FakeStep.reply("unused")) })
        maxRetries = 0
        this.throwOnToolError = throwOnToolError
        tools {
            readTool<OrderLookup>("lookup", "Look up an order", retry = ToolRetryPolicy.Transient(3)) { _, _ ->
                runs.incrementAndGet()
                if (started != null) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                throw CancellationException("socket closed by the client library")
            }
            writeTool<OrderLookup>(
                "charge", "Charge an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge-${input.id}" },
                retry = ToolRetryPolicy.Transient(3),
            ) { _, _, _ ->
                runs.incrementAndGet()
                if (started != null) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                throw CancellationException("socket closed by the client library")
            }
        }
    }

    private fun calling(tool: String) = listOf(FakeStep.toolCall(tool, arguments), FakeStep.reply("done"))

    @Test
    fun `a read tool that throws a cancellation while the loop is active fails as a tool error and is not retried`() = runTest {
        val runs = AtomicInteger()
        val events = agent(runs, steps = calling("lookup")).stream("look up o-1").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertTrue(finished.isError)
        assertEquals(ToolCallOutcome.Failed, finished.outcome)
        assertTrue("lookup" in finished.result && "cancelled" in finished.result, finished.result)
        assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a write tool that throws a cancellation while the loop is active is unknown under its key`() = runTest {
        val runs = AtomicInteger()
        val events = agent(runs, steps = calling("charge")).stream("charge o-1").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertEquals(TOLD_UNKNOWN, finished.result)
        assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text)
        assertEquals(1, runs.get())
    }

    @Test
    fun `with throwOnToolError a tool's own cancellation throws the tool failure, not a cancellation`() = runTest {
        val read = assertFailsWith<ToolException> {
            agent(throwOnToolError = true, steps = calling("lookup")).invoke("look up o-1")
        }
        assertEquals("KAIT-E104", read.code)
        assertTrue(read.cause is CancellationException)

        val write = assertFailsWith<UnknownToolOutcomeException> {
            agent(throwOnToolError = true, steps = calling("charge")).invoke("charge o-1")
        }
        assertEquals("charge-o-1", write.intentId)
    }

    @Test
    fun `a tool that throws a cancellation while the run scope is active returns a failed or unknown result`() = runTest {
        val runs = AtomicInteger()
        agent(runs).runScope {
            val read = tools.call(ToolCall("r1", "lookup", arguments), step = 0, index = 0)
            assertEquals(ToolCallOutcome.Failed, read.outcome)
            assertTrue(read.isError)
            val write = tools.call(ToolCall("w1", "charge", arguments), step = 0, index = 1)
            assertEquals(ToolCallOutcome.Unknown, write.outcome)
            assertEquals(TOLD_UNKNOWN, write.text)
        }
        assertEquals(2, runs.get())
    }

    /** Two calls of [tool] in one reply, at work together: "o-1" throws a cancellation of its own while "o-2" waits, which then returns. */
    private fun pairAgent(tool: String, model: FakeModel, runs: AtomicInteger): SimpleAgent {
        val siblingWaits = CompletableDeferred<Unit>()
        val thrown = CompletableDeferred<Unit>()
        suspend fun work(id: String): String {
            runs.incrementAndGet()
            if (id == "o-1") {
                siblingWaits.await()
                thrown.complete(Unit)
                throw CancellationException("socket closed by the client library")
            }
            siblingWaits.complete(Unit)
            thrown.await()
            delay(100.milliseconds)
            return "$tool of $id"
        }
        return createAgent {
            this.model = model
            maxRetries = 0
            tools {
                readTool<OrderLookup>("lookup", "Look up an order", retry = ToolRetryPolicy.Transient(3)) { input, _ -> work(input.id) }
                writeTool<OrderLookup>(
                    "charge", "Charge an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge-${input.id}" },
                    parallel = true,
                    retry = ToolRetryPolicy.Transient(3),
                ) { input, _, _ -> work(input.id) }
            }
        }
    }

    @Test
    fun `a call that throws a cancellation leaves the parallel call beside it running and the run answers`() = runTest {
        for ((tool, outcome) in listOf("lookup" to ToolCallOutcome.Failed, "charge" to ToolCallOutcome.Unknown)) {
            val runs = AtomicInteger()
            val pair = listOf("o-1", "o-2").map { ToolCall("call-$it", tool, buildJsonObject { put("id", it) }) }
            val model = FakeModel { request ->
                ModelResponse(if (request.messages.none { it is Message.ToolOutput }) Message.Assistant("", pair) else Message.Assistant("done"))
            }

            val events = pairAgent(tool, model, runs).stream("both orders").toList()

            val finished = events.filterIsInstance<AgentEvent.ToolFinished>().associate { it.id to it.outcome }
            assertEquals(mapOf("call-o-1" to outcome, "call-o-2" to ToolCallOutcome.Completed), finished, tool)
            val (cancelled, sibling) = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
            assertEquals(listOf("call-o-1", "call-o-2"), listOf(cancelled.toolCallId, sibling.toolCallId), tool)
            assertTrue(cancelled.isError, tool)
            assertEquals("$tool of o-2", sibling.text)
            assertFalse(sibling.isError, tool)
            assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text, tool)
            assertEquals(2, runs.get(), tool)
        }
    }

    @Test
    fun `cancelling the loop while a tool runs still cancels the run`() = runTest {
        for (tool in listOf("lookup", "charge")) {
            val started = CompletableDeferred<Unit>()
            val run = async { agent(started = started, steps = calling(tool)).invoke("go") }
            started.await()
            run.cancel()
            assertFailsWith<CancellationException>(tool) { run.await() }
        }
    }

    @Test
    fun `cancelling the run scope while a tool runs still cancels the scope`() = runTest {
        for (tool in listOf("lookup", "charge")) {
            val started = CompletableDeferred<Unit>()
            val scope = async {
                agent(started = started).runScope { tools.call(ToolCall("c1", tool, arguments), step = 0, index = 0) }
            }
            started.await()
            scope.cancel()
            assertFailsWith<CancellationException>(tool) { scope.await() }
        }
    }
}
