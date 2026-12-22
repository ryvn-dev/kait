package dev.ryvn.kait

import dev.ryvn.kait.core.RetryMiddleware
import dev.ryvn.kait.core.retryMiddleware
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RetryMiddlewareValidationTest {

    @Test
    fun `negative maxRetries and maxRetryAfter are rejected at construction with KAIT-E214`() {
        val builds = listOf<Pair<String, () -> Any>>(
            "maxRetries" to { RetryMiddleware<Unit>(maxRetries = -1) },
            "maxRetryAfter" to { RetryMiddleware<Unit>(maxRetryAfter = (-1).seconds) },
            "maxRetries" to { retryMiddleware<Unit>(maxRetries = -1) },
        )
        for ((name, build) in builds) {
            val error = assertFailsWith<KaitConfigurationException> { build() }
            assertEquals("KAIT-E214", error.code)
            assertEquals(RunOutcome.ConfigurationError, error.outcome)
            assertTrue(name in error.message.orEmpty(), error.message.orEmpty())
        }
    }

    @Test
    fun `a cap under the first wait, a zero hint cap and an endless wait are rejected with KAIT-E214`() {
        val builds = listOf<Pair<String, () -> Any>>(
            "maxBackoff" to { RetryMiddleware<Unit>(initialBackoff = 10.seconds, maxBackoff = 1.seconds) },
            "maxBackoff" to { retryMiddleware<Unit>(initialBackoff = 10.seconds) },
            "maxRetryAfter" to { RetryMiddleware<Unit>(maxRetryAfter = Duration.ZERO) },
            "maxRetryAfter" to { RetryMiddleware<Unit>(maxRetryAfter = Duration.INFINITE) },
            "initialBackoff" to { RetryMiddleware<Unit>(initialBackoff = Duration.INFINITE, maxBackoff = Duration.INFINITE) },
            "maxBackoff" to { RetryMiddleware<Unit>(maxBackoff = Duration.INFINITE) },
        )
        for ((name, build) in builds) {
            val error = assertFailsWith<KaitConfigurationException>(name) { build() }
            assertEquals("KAIT-E214", error.code)
            assertTrue(name in error.message.orEmpty(), error.message.orEmpty())
        }
        val equal = RetryMiddleware<Unit>(initialBackoff = 1.seconds, maxBackoff = 1.seconds)
        assertEquals(equal.initialBackoff, equal.maxBackoff)
    }

    @Test
    fun `a tool backoff that is not positive and finite is rejected with KAIT-E214`() {
        for (wait in listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE)) {
            for (build in listOf({ ToolRetryPolicy.Transient(initialBackoff = wait) }, { ToolRetryPolicy.Transient().withInitialBackoff(wait) })) {
                val error = assertFailsWith<KaitConfigurationException>("$wait") { build() }
                assertEquals("KAIT-E214", error.code)
                assertTrue("initialBackoff" in error.message.orEmpty(), error.message.orEmpty())
            }
        }
    }

    @Test
    fun `negative or zero backoff is rejected at construction`() {
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = (-1).milliseconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = (-1).seconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = Duration.ZERO) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = Duration.ZERO) }
    }
}
