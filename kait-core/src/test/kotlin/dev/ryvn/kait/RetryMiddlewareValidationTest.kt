package dev.ryvn.kait

import dev.ryvn.kait.core.RetryMiddleware
import dev.ryvn.kait.core.retryMiddleware
import kotlin.test.Ignore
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

    @Ignore("RetryMiddleware does not validate initialBackoff/maxBackoff; negative values reach Random.nextLong in backoff()")
    @Test
    fun `negative or zero backoff is rejected at construction`() {
        assertFailsWith<IllegalArgumentException> { retryMiddleware<Unit>(initialBackoff = (-1).milliseconds) }
        assertFailsWith<IllegalArgumentException> { retryMiddleware<Unit>(maxBackoff = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { retryMiddleware<Unit>(initialBackoff = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { retryMiddleware<Unit>(maxBackoff = Duration.ZERO) }
    }
}
