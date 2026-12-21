package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

@Serializable
internal data class AttemptItem(val item: String)

/** A retried call is one logical call: each attempt is admitted and executed, but it is counted and announced once. */
class ToolAttemptCountsTest {
    private val executions = AtomicInteger()
    private val admissions = AtomicInteger()
    private val restrictionChecks = AtomicInteger()
    private val keys = CopyOnWriteArrayList<String>()
    private val retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds)

    private fun agent(chatModel: ChatModel): SimpleAgent = createAgent {
        model = chatModel
        maxRetries = 0
        restrictTools("counting") { _, _ ->
            restrictionChecks.incrementAndGet()
            ToolDecision.Allow
        }
        middleware { use(toolCallLimitMiddleware(1)) }
        tools {
            readTool<AttemptItem>(
                "lookup", "Look up an item",
                allow = { _, _ ->
                    admissions.incrementAndGet()
                    ToolDecision.Allow
                },
                retry = retry,
            ) { input, _ ->
                if (executions.incrementAndGet() < 3) throw IllegalStateException("flaky attempt ${executions.get()}")
                "found ${input.item}"
            }
            writeTool<AttemptItem>(
                "refund", "Refund an item",
                allow = { _, _ ->
                    admissions.incrementAndGet()
                    ToolDecision.Allow
                },
                idempotencyKey = { input, _ -> "refund:${input.item}" },
                retry = retry,
            ) { input, _, key ->
                keys += key
                if (executions.incrementAndGet() < 3) throw ToolException("refund", "refund service unavailable")
                "refunded ${input.item}"
            }
        }
    }

    private fun call(tool: String): FakeModel =
        FakeModel.ofSteps(FakeStep.toolCall(tool, buildJsonObject { put("item", "x") }), FakeStep.reply("done"))

    @Test
    fun `two transient failures then a success run three attempts as one logical call with one event pair`() = runTest {
        val model = call("lookup")

        val events = agent(model).stream("go").toList()

        assertEquals(3, executions.get())
        assertEquals(3, admissions.get())
        assertEquals(3, restrictionChecks.get())
        assertEquals(2, model.requests.size)
        assertEquals(1, events.filterIsInstance<AgentEvent.ToolStarted>().size)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("found x", finished.result)
        assertEquals(ToolCallOutcome.Completed, finished.outcome)
        assertIs<AgentEvent.Completed>(events.last())
    }

    @Test
    fun `a keyed write retried twice runs every attempt under the same key`() = runTest {
        val result = agent(call("refund")).invoke("go")

        assertEquals("done", result.text)
        assertEquals(listOf("refund:x", "refund:x", "refund:x"), keys)
        assertEquals(3, admissions.get())
        assertEquals(3, restrictionChecks.get())
        assertEquals(2, result.providerAttempts)
        assertEquals("refunded x", result.messages.filterIsInstance<Message.ToolOutput>().single().text)
    }
}
