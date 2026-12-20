@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
        assertTrue("KAIT-E123" in finished.result && "charge-o-1" in finished.result, finished.result)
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
            assertTrue("charge-o-1" in write.text, write.text)
        }
        assertEquals(2, runs.get())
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
