package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReadToolTimeoutRetryTest {

    private fun lookupThenReply(): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(
            name = "lookup",
            arguments = buildJsonObject { put("city", "A") },
            id = "call_1",
        ),
        FakeStep.reply("Done."),
    )

    private fun lastToolResult(model: FakeModel): Message.ToolOutput =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    @Test
    fun `tool timeout is an overall bound including retry attempts and backoff`() = runTest {
        var attempts = 0
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>(
                    "lookup",
                    "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 100.milliseconds),
                ) {
                    attempts++
                    if (attempts == 1) throw IllegalStateException("upstream down")
                    delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val start = testScheduler.currentTime
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(2, attempts)
        assertEquals(1_000, testScheduler.currentTime - start)
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertEquals("Error: tool 'lookup' timed out after 1s.", toolResult.text)
    }

    @Test
    fun `a timed-out read ends as an error result and is not retried`() = runTest {
        var attempts = 0
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>(
                    "lookup",
                    "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 100.milliseconds),
                ) {
                    attempts++
                    delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val start = testScheduler.currentTime
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(1, attempts)
        assertEquals(1_000, testScheduler.currentTime - start)
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertEquals("Error: tool 'lookup' timed out after 1s.", toolResult.text)
    }

    @Test
    fun `a timed-out write ends Unknown and is not retried`() = runTest {
        var attempts = 0
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(
                name = "pay",
                arguments = buildJsonObject { put("city", "A") },
                id = "call_1",
            ),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "pay",
                    "Pay",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.city}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 100.milliseconds),
                ) { _, _, _ ->
                    attempts++
                    delay(5_000)
                    "paid"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val start = testScheduler.currentTime
        val events = agent.stream("go").toList()
        assertEquals(1, attempts)
        assertEquals(1_000, testScheduler.currentTime - start)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertTrue(finished.isError)
        assertEquals(
            "Error: It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
                "Tell the user that it is not known whether it was done, and that it has to be checked. " +
                "Do not say that it was processed or started.",
            finished.result,
        )
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertEquals(finished.result, toolResult.text)
    }

    @Test
    fun `read tool failure without timeout is retried and final error keeps its text`() = runTest {
        var attempts = 0
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>(
                    "lookup",
                    "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 100.milliseconds),
                ) {
                    attempts++
                    throw ToolException("lookup", "upstream down")
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        agent.invoke("go")
        assertEquals(2, attempts)
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertTrue(toolResult.text.contains("upstream down"), toolResult.text)
    }
}
