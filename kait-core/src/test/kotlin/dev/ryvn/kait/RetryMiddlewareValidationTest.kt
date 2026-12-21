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
    fun `defect to fix - an initial backoff above the cap and an unvalidated tool backoff are accepted today`() {
        val capped = RetryMiddleware<Unit>(initialBackoff = 10.seconds, maxBackoff = 1.seconds)
        assertEquals(10.seconds, capped.initialBackoff)
        assertEquals(1.seconds, capped.maxBackoff)

        assertEquals((-1).seconds, ToolRetryPolicy.Transient(initialBackoff = (-1).seconds).initialBackoff)
        assertEquals(Duration.ZERO, ToolRetryPolicy.Transient(initialBackoff = Duration.ZERO).initialBackoff)
        assertEquals((-1).seconds, ToolRetryPolicy.Transient().withInitialBackoff((-1).seconds).initialBackoff)
    }

    @Test
    fun `negative or zero backoff is rejected at construction`() {
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = (-1).milliseconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = (-1).seconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = Duration.ZERO) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = Duration.ZERO) }
    }
}
