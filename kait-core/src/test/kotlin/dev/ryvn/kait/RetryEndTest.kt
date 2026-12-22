package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class RetryEndInput(val item: String)

/** How a retried call ends: with every attempt's failure kept, and without a wait the run cannot outlast. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalKaitApi::class)
class RetryEndTest {
    private val call = FakeStep.toolCall("ship", buildJsonObject { put("item", "a") })

    @Test
    fun `the last provider error carries the earlier ones, once each`() = runTest {
        val failures = listOf(ProviderException(500, "first"), ProviderException(502, "second"), ProviderException(400, "last"))
        val agent = createAgent {
            model = FakeModel.ofSteps(*failures.map { FakeStep.error(it) }.toTypedArray())
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("go") }
        assertSame(failures[2], error)
        assertEquals(failures.take(2), error.suppressed.toList())
        assertTrue(failures.take(2).all { it.suppressed.isEmpty() })
    }

    @Test
    fun `one exception thrown by every attempt is not suppressed into itself`() = runTest {
        val same = ProviderException(500, "down")
        val agent = createAgent {
            model = FakeModel { throw same }
            maxRetries = 2
        }
        assertSame(same, assertFailsWith<ProviderException> { agent.invoke("go") })
        assertTrue(same.suppressed.isEmpty())
    }

    @Test
    fun `the unknown outcome of a retried write carries every attempt's failure`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(call)
            throwOnToolError = true
            tools {
                writeTool<RetryEndInput>(
                    "ship", "Ships an item", allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "ship:${input.item}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                ) { _, _, _ -> error("attempt ${++attempts}") }
            }
        }
        val last = assertFailsWith<UnknownToolOutcomeException> { agent.invoke("go") }.cause!!
        assertEquals("attempt 3", last.message)
        assertEquals(listOf("attempt 1", "attempt 2"), last.suppressed.map { it.message })
    }

    @Test
    fun `a backoff the run cannot outlast is not slept and is logged`() = runTest {
        CapturedLogs.clear()
        val agent = createAgent {
            model = FakeModel { throw RateLimitException(5.seconds) }
            timeout = 5.seconds
        }
        assertFailsWith<RateLimitException> { agent.invoke("go") }
        assertEquals(0, currentTime)
        val line = CapturedLogs.from("dev.ryvn.kait").single { it.level == Level.WARN }
        assertTrue("would outlive the run" in line.message, line.toString())
        assertEquals(5000L, line.keyValues["delayMillis"])
        assertEquals(1, line.keyValues["attempts"])
    }

    @Test
    fun `a tool retry the run cannot outlast ends the call and leaves the time to the model`() = runTest {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(call, FakeStep.reply("sorry"))
            timeout = 20.seconds
            tools {
                readTool<RetryEndInput>("ship", "Reads", ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 60.seconds)) {
                    attempts++
                    error("down")
                }
            }
        }
        assertEquals("sorry", agent.invoke("go").text)
        assertEquals(1, attempts)
        assertEquals(0, currentTime)
    }

    @Test
    fun `the limit of a run scope counts, and the nearer of two limits wins`() = runTest {
        var attempts = 0
        val inner = createAgent {
            model = FakeModel { attempts++; throw RateLimitException(5.seconds) }
            timeout = 100.seconds
        }
        val outer = createAgent {
            model = FakeModel.scripted("unused")
            timeout = 4.seconds
        }
        assertFailsWith<RateLimitException> { outer.runScope(Unit) { inner.invoke("go") } }
        assertEquals(1, attempts)
        assertEquals(0, currentTime)
    }
}
