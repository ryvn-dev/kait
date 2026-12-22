package dev.ryvn.kait.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The one retry delay of model and tool retries: exponential from the first wait, equal jitter, a cap, no overflow. */
class RetryDelayTest {
    private val lowest = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0

        override fun nextLong(until: Long): Long = 0
    }

    private val highest = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0

        override fun nextLong(until: Long): Long = until - 1
    }

    private val retries = listOf(1, 2, 3, 4, 5, 6, 7, Int.MAX_VALUE)

    @Test
    fun `delayBounds - each retry waits within the upper half of a window that doubles from 200 ms to the 5 s cap`() {
        val low = retries.map { retryDelay(200.milliseconds, 5.seconds, it, lowest).inWholeMilliseconds }
        val high = retries.map { retryDelay(200.milliseconds, 5.seconds, it, highest).inWholeMilliseconds }

        assertEquals(listOf(100L, 200, 400, 800, 1600, 2500, 2500, 2500), low)
        assertEquals(listOf(200L, 400, 800, 1600, 3200, 5000, 5000, 5000), high)
    }

    @Test
    fun `a window with an odd number of milliseconds starts its half at the rounded up middle`() {
        assertEquals(3.milliseconds, retryDelay(5.milliseconds, 5.seconds, 1, lowest))
        assertEquals(5.milliseconds, retryDelay(5.milliseconds, 5.seconds, 1, highest))
        assertEquals(1.milliseconds, retryDelay(1.milliseconds, 5.seconds, 1, lowest))
    }

    @Test
    fun `a sampled delay stays inside its window for any seed`() {
        val random = Random(20261222)
        repeat(2_000) {
            val retry = 1 + random.nextInt(8)
            val window = minOf(200L shl (retry - 1), 5_000L)
            val wait = retryDelay(200.milliseconds, 5.seconds, retry, random).inWholeMilliseconds
            assertTrue(wait in (window + 1) / 2..window, "retry $retry waited $wait ms outside ${(window + 1) / 2}..$window")
        }
    }

    @Test
    fun `tool retries cap at 5 s, or at a first wait that is longer`() {
        assertEquals(5.seconds, toolRetryDelay(200.milliseconds, Int.MAX_VALUE, highest))
        assertEquals(30.seconds, toolRetryDelay(30.seconds, 1, highest))
        assertEquals(15.seconds, toolRetryDelay(30.seconds, 1, lowest))
        assertEquals(30.seconds, toolRetryDelay(30.seconds, 4, highest))
    }

    @Test
    fun `zero, negative and sub-millisecond first waits neither overflow nor wait below what was asked`() {
        assertEquals(Duration.ZERO, retryDelay(Duration.ZERO, 5.seconds, 3, highest))
        assertEquals(Duration.ZERO, retryDelay((-1).seconds, 5.seconds, 3, highest))
        assertEquals(1.milliseconds, retryDelay(500.microseconds, 5.seconds, 1, lowest))
    }

    @Test
    fun `infinite or huge durations and the last retry number saturate instead of throwing`() {
        assertTrue(retryDelay(Duration.INFINITE, Duration.INFINITE, Int.MAX_VALUE, highest).isPositive())
        assertTrue(retryDelay(1.milliseconds, Duration.INFINITE, Int.MAX_VALUE, lowest).isPositive())
        assertEquals(5.seconds, retryDelay(Duration.INFINITE, 5.seconds, 2, highest))
        assertFailsWith<IllegalArgumentException> { retryDelay(200.milliseconds, 5.seconds, 0, lowest) }
    }
}
