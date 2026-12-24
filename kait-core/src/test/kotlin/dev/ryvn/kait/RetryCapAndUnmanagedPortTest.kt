@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.RetryMiddleware
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class CoverageGapOrder(val id: String)

class RetryCapAndUnmanagedPortTest {
    @Test
    fun `retry defaults are the documented bounds`() {
        val middleware = RetryMiddleware<Unit>()
        assertEquals(3, middleware.maxRetries)
        assertEquals(200.milliseconds, middleware.initialBackoff)
        assertEquals(5.seconds, middleware.maxBackoff)
        assertEquals(60.seconds, middleware.maxRetryAfter)
    }

    @Test
    fun `negative retry count and retry after cap are rejected with KAIT-E214`() {
        assertEquals("KAIT-E214", assertFailsWith<KaitConfigurationException> { RetryMiddleware<Unit>(maxRetries = -1) }.code)
        assertEquals(
            "KAIT-E214",
            assertFailsWith<KaitConfigurationException> { RetryMiddleware<Unit>(maxRetryAfter = (-1).milliseconds) }.code,
        )
    }

    @Test
    fun `zero or negative retry backoff is rejected with KAIT-E214 by the class and the factory`() {
        val builds = listOf<Pair<String, () -> Any>>(
            "initialBackoff" to { RetryMiddleware<Unit>(initialBackoff = Duration.ZERO) },
            "initialBackoff" to { RetryMiddleware<Unit>(initialBackoff = (-1).milliseconds) },
            "maxBackoff" to { RetryMiddleware<Unit>(maxBackoff = Duration.ZERO) },
            "maxBackoff" to { RetryMiddleware<Unit>(maxBackoff = (-1).milliseconds) },
            "initialBackoff" to { retryMiddleware<Unit>(initialBackoff = Duration.ZERO) },
            "maxBackoff" to { retryMiddleware<Unit>(maxBackoff = (-5).seconds) },
        )
        for ((name, build) in builds) {
            val error = assertFailsWith<KaitConfigurationException> { build() }
            assertEquals("KAIT-E214", error.code)
            assertEquals(RunOutcome.ConfigurationError, error.outcome)
            assertTrue(name in error.message.orEmpty(), error.message.orEmpty())
        }
    }

    @Test
    fun `zero retries is one attempt and no wait`() = runTest {
        var calls = 0
        val agent = dev.ryvn.kait.core.createAgent {
            maxRetries = 0
            model = FakeModel { _ ->
                calls++
                throw ProviderException(503, "busy")
            }
        }

        val error = assertFailsWith<ProviderException> { agent.invoke("go") }

        assertEquals(503, error.statusCode)
        assertEquals(1, calls)
        assertEquals(0, currentTime)
    }

    @Test
    fun `providerAttemptCount counts the run's attempts, retries included`() = runTest {
        var calls = 0
        val seen = mutableListOf<Int>()
        val agent = dev.ryvn.kait.core.createAgent {
            model = FakeModel { _ ->
                calls++
                if (calls == 1) throw ProviderException(503, "busy")
                ModelResponse(Message.Assistant("done"), Usage(1, 1))
            }
            middleware {
                afterAgent { state ->
                    seen += kotlinx.coroutines.currentCoroutineContext()[KaitRun]!!.providerAttemptCount()
                    state
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(listOf(2), seen)
        assertEquals(2, result.providerAttempts)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `maxBackoff caps the exponential delay`() = runTest {
        var attempts = 0
        val middleware = retryMiddleware<Unit>(
            maxRetries = 3,
            initialBackoff = 60.milliseconds,
            maxBackoff = 100.milliseconds,
        )
        val request = ModelRequest(model = FakeModel.scripted("ok"), messages = emptyList())
        val startedAt = currentTime
        val response = middleware.wrapModelCall(request, Unit) {
            attempts++
            if (attempts < 4) throw ProviderException(500, "boom")
            ModelResponse(Message.Assistant("ok"), Usage(), FinishReason.Stop)
        }
        assertEquals("ok", response.message.text)
        assertEquals(4, attempts)
        val elapsed = currentTime - startedAt
        assertTrue(elapsed in 130..260, "elapsed ${elapsed}ms")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `rate limit with an unknown retry delay waits the default backoff`() = runTest {
        var attempts = 0
        val middleware = retryMiddleware<Unit>(
            maxRetries = 1,
            initialBackoff = 100.milliseconds,
            maxBackoff = 100.milliseconds,
        )
        val request = ModelRequest(model = FakeModel.scripted("ok"), messages = emptyList())
        val startedAt = currentTime
        val response = middleware.wrapModelCall(request, Unit) {
            attempts++
            if (attempts == 1) throw RateLimitException()
            ModelResponse(Message.Assistant("ok"), Usage(), FinishReason.Stop)
        }
        assertEquals("ok", response.message.text)
        assertEquals(2, attempts)
        val elapsed = currentTime - startedAt
        assertTrue(elapsed in 50..100, "elapsed ${elapsed}ms")
    }

    @Test
    fun `unmanaged tool port rejects duplicate tool names`() {
        fun lookup(): Tool = ToolsBuilder<Any?>().apply {
            readTool<CoverageGapOrder>("lookup", "Lookup") { "found ${it.id}" }
        }.build().single()

        val error = assertFailsWith<IllegalArgumentException> {
            listOf(lookup(), lookup()).asUnmanagedPort(context = null, runId = "run-1")
        }
        assertTrue("lookup" in error.message.orEmpty(), error.message.orEmpty())
    }

    @Test
    fun `unmanaged tool port reports an unknown write outcome as unknown`() = runTest {
        val tools = ToolsBuilder<Any?>().apply {
            writeTool<CoverageGapOrder>(
                "book", "Book",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "book-${input.id}" },
            ) { _, _, _ ->
                throw UnknownToolOutcomeException("book", "book-7")
            }
        }.build()
        val result = tools.asUnmanagedPort(context = null, runId = "run-1")
            .call(ToolCall("call_book", "book", buildJsonObject { put("id", "7") }), step = 0, index = 0)
        assertTrue(result.isError)
        assertEquals(ToolCallOutcome.Unknown, result.outcome)
        assertTrue("KAIT-E123" in result.text, result.text)
        assertTrue("book-7" in result.text, result.text)
    }

    @Test
    fun `unmanaged tool port does not swallow cancellation`() = runTest {
        val tools = ToolsBuilder<Any?>().apply {
            readTool<CoverageGapOrder>("lookup", "Lookup") {
                throw CancellationException("caller went away")
            }
        }.build()
        val port = tools.asUnmanagedPort(context = null, runId = "run-1")
        val call = async { port.call(ToolCall("call_lookup", "lookup", buildJsonObject { put("id", "7") }), step = 0, index = 0) }
        assertFailsWith<CancellationException> { call.await() }
    }
}
