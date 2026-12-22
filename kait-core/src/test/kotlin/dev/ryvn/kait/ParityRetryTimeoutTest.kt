@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class ParityRetryInput(val item: String)

class ParityRetryTimeoutTest {

    @Test
    fun `a rate limit waits the provider retry-after hint before the next attempt`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                if (attempts == 1) throw RateLimitException(retryAfter = 45.seconds)
                ModelResponse(Message.Assistant("ok"), Usage(3, 2), FinishReason.Stop)
            }
        }
        val started = currentTime
        val result = agent.invoke("go")
        assertEquals("ok", result.text)
        assertEquals(2, attempts)
        assertEquals(45_000, currentTime - started)
        assertEquals(2, result.providerAttempts)
        assertEquals(Usage(3, 2), result.usage)
        assertEquals(1, result.messages.count { it is Message.Assistant })
    }

    @Test
    fun `a server failure retries after the normal backoff not a provider hint`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                if (attempts == 1) throw ProviderException(503, "unavailable")
                ModelResponse(Message.Assistant("ok"))
            }
        }
        val started = currentTime
        assertEquals("ok", agent.invoke("go").text)
        assertEquals(2, attempts)
        assertTrue(currentTime - started < 5_000, "elapsed ${currentTime - started}")
    }

    @Test
    fun `a non-retryable provider failure and an unclassified error each make one attempt`() = runTest {
        var clientAttempts = 0
        val clientAgent = createAgent {
            model = FakeModel {
                clientAttempts++
                throw ProviderException(400, "bad request")
            }
        }
        assertFailsWith<ProviderException> { clientAgent.invoke("go") }
        assertEquals(1, clientAttempts)

        var unknownAttempts = 0
        val unknownAgent = createAgent {
            model = FakeModel {
                unknownAttempts++
                throw IllegalStateException("boom")
            }
        }
        assertFailsWith<IllegalStateException> { unknownAgent.invoke("go") }
        assertEquals(1, unknownAttempts)
    }

    @Test
    fun `cancelling during model retry backoff stops the wait and no further attempt runs`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                throw RateLimitException(retryAfter = 30.seconds)
            }
        }
        val running = async { agent.invoke("go") }
        runCurrent()
        assertEquals(1, attempts)
        running.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { running.await() }
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun `a wait the run timeout would cut is not started and the run ends with the provider error`() = runTest {
        var attempts = 0
        val agent = createAgent {
            timeout = 1.seconds
            model = FakeModel {
                attempts++
                throw RateLimitException(retryAfter = 30.seconds)
            }
        }
        val error = assertFailsWith<RateLimitException> { agent.invoke("go") }
        assertEquals(1, attempts)
        assertEquals(30.seconds, error.retryAfter)
        assertEquals(0, currentTime)
    }

    @Test
    fun `cancelling during tool retry backoff stops the wait and the handler is not called again`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("item", "a") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityRetryInput>(
                    "lookup", "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 30.seconds),
                ) {
                    attempts++
                    throw IllegalStateException("down")
                }
            }
        }
        val running = async { agent.invoke("go") }
        runCurrent()
        assertEquals(1, attempts)
        running.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { running.await() }
        advanceTimeBy(90.seconds)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun `a denial on a retry attempt ends the call without running the handler again`() = runTest {
        var attempts = 0
        var checks = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book", buildJsonObject { put("item", "a") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<ParityRetryInput>(
                    "book", "Book",
                    allow = { _, _ ->
                        checks++
                        if (checks == 1) ToolDecision.Allow else ToolDecision.Deny("no longer allowed")
                    },
                    idempotencyKey = { input, _ -> "book:${input.item}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) { _, _, _ ->
                    attempts++
                    throw ToolException("book", "not booked yet")
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(1, attempts)
        assertEquals(2, checks)
        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("no longer allowed" in output.text, output.text)
    }

    @Test
    fun `argument errors are not retried and cost no backoff wait`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("wrong", "a") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityRetryInput>(
                    "lookup", "Lookup",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 30.seconds),
                ) {
                    attempts++
                    "found"
                }
            }
        }
        val started = currentTime
        val result = agent.invoke("go")
        assertEquals(0, attempts)
        assertEquals(0, currentTime - started)
        assertTrue(result.messages.filterIsInstance<Message.ToolOutput>().single().isError)
    }

    @Test
    fun `a retrying tool does not retry its sibling and the sibling result is kept`() = runTest {
        var flakyAttempts = 0
        var steadyAttempts = 0
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(
                            ToolCall("c1", "flaky", buildJsonObject { put("item", "a") }),
                            ToolCall("c2", "steady", buildJsonObject { put("item", "b") }),
                        ),
                    ),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
            }
        }
        val agent = createAgent {
            this.model = model
            tools {
                readTool<ParityRetryInput>(
                    "flaky", "Flaky",
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) {
                    flakyAttempts++
                    if (flakyAttempts < 3) throw IllegalStateException("flaky")
                    "recovered"
                }
                readTool<ParityRetryInput>("steady", "Steady") {
                    steadyAttempts++
                    "steady result"
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(3, flakyAttempts)
        assertEquals(1, steadyAttempts)
        val outputs = result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2"), outputs.map { it.toolCallId })
        assertEquals("recovered", outputs[0].text)
        assertEquals("steady result", outputs[1].text)
    }

    @Test
    fun `the provider attempt cap stops a call even when per-call retries remain`() = runTest {
        var attempts = 0
        val agent = createAgent {
            maxRetries = 10
            maxProviderAttempts = 2
            model = FakeModel {
                attempts++
                throw ProviderException(503, "unavailable")
            }
        }
        assertFailsWith<Exception> { agent.invoke("go") }
        assertEquals(2, attempts)
    }
}
