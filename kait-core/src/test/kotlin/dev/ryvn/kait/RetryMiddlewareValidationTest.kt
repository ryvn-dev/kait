package dev.ryvn.kait

import dev.ryvn.kait.core.RetryMiddleware
import dev.ryvn.kait.core.retryMiddleware
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RetryMiddlewareValidationTest {

    @Test
    fun `negative maxRetries and maxRetryAfter are rejected at construction`() {
        assertFailsWith<IllegalArgumentException> { RetryMiddleware<Unit>(maxRetries = -1) }
        assertFailsWith<IllegalArgumentException> { RetryMiddleware<Unit>(maxRetryAfter = (-1).seconds) }
    }

    @Test
    fun `negative or zero backoff is rejected at construction`() {
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = (-1).milliseconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = (-1).seconds) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(initialBackoff = Duration.ZERO) }
        assertFailsWith<KaitConfigurationException> { retryMiddleware<Unit>(maxBackoff = Duration.ZERO) }
    }
}
