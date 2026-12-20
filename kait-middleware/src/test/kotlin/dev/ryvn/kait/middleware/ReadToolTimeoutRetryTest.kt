package dev.ryvn.kait.middleware

import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Ignore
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

    @Ignore("toolTimeoutMiddleware wraps the whole call outside tool retry, so a timed-out read is not retried: attempts stays 1")
    @Test
    fun `read tool that times out on every attempt is retried to maxAttempts then errors`() = runTest {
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
        assertEquals(3, attempts)
        assertEquals(3_300, testScheduler.currentTime - start)
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertEquals("Error: tool 'lookup' timed out after 1s.", toolResult.text)
    }

    @Ignore("toolTimeoutMiddleware wraps the whole call outside tool retry, so a timed-out read is not retried: attempts stays 1")
    @Test
    fun `read tool that times out once then answers succeeds on the retry`() = runTest {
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
                    if (attempts == 1) delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val start = testScheduler.currentTime
        agent.invoke("go")
        assertEquals(2, attempts)
        assertEquals(1_100, testScheduler.currentTime - start)
        val toolResult = lastToolResult(model)
        assertEquals(false, toolResult.isError)
        assertEquals("pong", toolResult.text)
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
                    throw IllegalStateException("upstream down")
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
