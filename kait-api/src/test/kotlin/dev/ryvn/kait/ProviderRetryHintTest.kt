@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A provider failure carries the wait the provider asked for only when an adapter built it with providerFailure. */
class ProviderRetryHintTest {
    @Test
    fun `providerFailure keeps the status, message, cause and the wait the provider asked for`() {
        val cause = IOException("upstream closed")
        val failure = providerFailure(503, "Provider error (HTTP 503)", 1501.milliseconds, cause)
        assertEquals(503, failure.statusCode)
        assertEquals("KAIT-E301: Provider error (HTTP 503)", failure.message)
        assertSame(cause, failure.cause)
        assertEquals(1501.milliseconds, failure.retryAfter)
        assertEquals(RunOutcome.ProviderFailure, failure.outcome)
    }

    @Test
    fun `a zero wait is kept and no wait is null`() {
        assertEquals(Duration.ZERO, providerFailure(503, "busy", Duration.ZERO).retryAfter)
        assertNull(providerFailure(null, "unreachable", null).retryAfter)
        assertNull(ProviderException(503, "busy").retryAfter)
    }

    @Test
    fun `a negative wait is refused`() {
        val refused = assertFailsWith<IllegalArgumentException> { providerFailure(503, "busy", (-1).seconds) }
        assertTrue("retryAfter" in refused.message.orEmpty(), refused.message)
    }
}
