@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.ProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The model retry follows the provider's own answer to whether to retry, and waits as long as the provider asked, within
 * maxRetryAfter; the wait alone never makes a failure retried.
 */
class ProviderRetryAfterTest {
    private class Run(val attempts: Int, val waited: Long, val answer: String?, val error: Throwable?)

    private suspend fun TestScope.run(first: Throwable, runTimeout: Duration? = 120.seconds): Run {
        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                if (attempts == 1) throw first
                ModelResponse(Message.Assistant("ok"), Usage(), FinishReason.Stop)
            }
            timeout = runTimeout
        }
        val started = testScheduler.currentTime
        val outcome = runCatching { agent.invoke("go").text }
        return Run(attempts, testScheduler.currentTime - started, outcome.getOrNull(), outcome.exceptionOrNull())
    }

    @Test
    fun `hint - a 503, a 502 and a 429 wait exactly the seconds the provider named before the second attempt`() = runTest {
        for (failure in listOf(providerFailure(503, "overloaded", 3.seconds), providerFailure(502, "bad gateway", 1501.milliseconds), RateLimitException(7.seconds))) {
            val expected = (failure as? RateLimitException)?.retryAfter ?: (failure as ProviderException).retryAfter!!
            val run = run(failure)
            assertEquals("ok", run.answer, failure.toString())
            assertEquals(2, run.attempts)
            assertEquals(expected.inWholeMilliseconds, run.waited, failure.toString())
        }
    }

    @Test
    fun `hint - a wait of zero is honoured, not replaced by the policy delay`() = runTest {
        for (failure in listOf(providerFailure(503, "overloaded", Duration.ZERO), RateLimitException(Duration.ZERO))) {
            val run = run(failure)
            assertEquals(2, run.attempts, failure.toString())
            assertEquals(0L, run.waited, failure.toString())
        }
    }

    @Test
    fun `hint - a longer wait than maxRetryAfter is not retried and the failure still names the wait`() = runTest {
        for (failure in listOf(providerFailure(503, "overloaded", 90.minutes), RateLimitException(61.seconds))) {
            val run = run(failure, runTimeout = null)
            assertEquals(1, run.attempts, failure.toString())
            assertEquals(0L, run.waited, failure.toString())
            assertEquals(failure, run.error)
        }
        assertEquals(2, run(RateLimitException(60.seconds), runTimeout = null).attempts)
    }

    @Test
    fun `status - a request timeout and a conflict are retried like a 5xx, and other 4xx are not`() = runTest {
        for (status in listOf(408, 409, 500, 503)) assertEquals(2, run(ProviderException(status, "try again")).attempts, "$status")
        for (status in listOf(400, 404, 410, 422)) assertEquals(1, run(ProviderException(status, "no")).attempts, "$status")
    }

    @Test
    fun `answer - a provider that says to retry has any status retried, after its wait, within maxRetries`() = runTest {
        for (status in listOf(400, 401, 404, 429)) {
            val run = run(providerFailure(status, "try again", null, shouldRetry = true))
            assertEquals(2, run.attempts, "$status")
            assertEquals("ok", run.answer, "$status")
        }
        assertEquals(3_000L, run(providerFailure(400, "try again", 3.seconds, shouldRetry = true)).waited)

        var attempts = 0
        val agent = createAgent {
            model = FakeModel {
                attempts++
                throw providerFailure(400, "try again", null, shouldRetry = true)
            }
            maxRetries = 2
        }
        assertEquals(400, assertFailsWith<ProviderException> { agent.invoke("go") }.statusCode)
        assertEquals(3, attempts)
    }

    @Test
    fun `answer - a provider that says not to retry has no status retried`() = runTest {
        for (status in listOf(null, 408, 409, 500, 503)) {
            val failure = providerFailure(status, "do not retry", 1.seconds, shouldRetry = false)
            val run = run(failure)
            assertEquals(1, run.attempts, "$status")
            assertEquals(0L, run.waited, "$status")
            assertEquals(failure, run.error)
        }
    }

    @Test
    fun `answer - a reply that cannot be read is not retried though the provider says to retry`() = runTest {
        assertEquals(1, run(providerFailure(null, "unreadable", null, ProtocolException("bad chunk"), shouldRetry = true)).attempts)
    }

    @Test
    fun `hint - a failure that is not retried stays not retried when it names a wait`() = runTest {
        val ineligible = listOf(
            providerFailure(400, "bad request", 1.seconds),
            providerFailure(401, "the key was refused", Duration.ZERO),
            providerFailure(429, "insufficient_quota", 2.seconds),
            providerFailure(503, "overloaded", 1.seconds, ProtocolException("bad chunk")),
        )
        for (failure in ineligible) {
            val run = run(failure)
            assertEquals(1, run.attempts, failure.toString())
            assertEquals(0L, run.waited, failure.toString())
            assertEquals(failure, run.error)
        }
    }

    @Test
    fun `hint - a wait past the end of the run is not started and the provider error is thrown`() = runTest {
        for (runTimeout in listOf(1.seconds, 3.seconds)) {
            val run = run(providerFailure(503, "overloaded", 3.seconds), runTimeout)
            assertEquals(1, run.attempts, "run timeout $runTimeout")
            assertEquals(0L, run.waited)
            assertEquals(503, assertIs<ProviderException>(run.error).statusCode)
        }
    }

    private suspend fun retrySource(runId: String, first: Throwable): String {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val agent = createAgent<Unit> {
            model = FakeModel {
                attempts++
                if (attempts == 1) throw first
                ModelResponse(Message.Assistant("ok"), Usage(), FinishReason.Stop)
            }
            executionStore = store
        }
        agent.start("go", Unit, runId, owner = null)
        val events = store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }
        return events.single { it["kind"]!!.jsonPrimitive.content == "retry.scheduled" }["source"]!!.jsonPrimitive.content
    }

    @Test
    fun `the run record names the header as the source of a hinted wait, zero included, and the policy otherwise`() = runTest {
        assertEquals("header", retrySource("hinted", providerFailure(503, "overloaded", 2.seconds)))
        assertEquals("header", retrySource("zero", providerFailure(503, "overloaded", Duration.ZERO)))
        assertEquals("policy", retrySource("plain", ProviderException(503, "overloaded")))
    }
}
