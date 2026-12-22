package dev.ryvn.kait.core

import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The longest wait between two attempts of a tool call, unless its policy's first wait is longer. */
internal val TOOL_RETRY_CAP: Duration = 5.seconds

/**
 * The wait before retry [retry], 1 for the retry after the first attempt: a window that starts at [initial] and
 * doubles with each later retry, never past [cap], sampled uniformly from its upper half, `ceil(window / 2)` to
 * `window` milliseconds inclusive (equal jitter). A sub-millisecond [initial] counts as one millisecond; nothing
 * overflows, however large [retry] or the durations.
 */
internal fun retryDelay(initial: Duration, cap: Duration, retry: Int, random: Random = Random.Default): Duration {
    require(retry >= 1) { "retry counts from 1, but was $retry" }
    val ceiling = cap.wholeMillisRoundedUp()
    var window = initial.wholeMillisRoundedUp().coerceAtMost(ceiling)
    var doublings = retry - 1
    while (doublings > 0 && window in 1 until ceiling) {
        window = if (window > ceiling / 2) ceiling else window * 2
        doublings--
    }
    val floor = window - window / 2
    return (floor + random.nextLong(window - floor + 1)).milliseconds
}

/** The wait before retry [retry] of a tool call under a policy whose first wait is [initial]: [retryDelay] capped at [TOOL_RETRY_CAP], or at [initial] when that is longer. */
internal fun toolRetryDelay(initial: Duration, retry: Int, random: Random = Random.Default): Duration =
    retryDelay(initial, maxOf(TOOL_RETRY_CAP, initial), retry, random)

private fun Duration.wholeMillisRoundedUp(): Long {
    if (!isPositive()) return 0
    val whole = inWholeMilliseconds
    return if (whole < Long.MAX_VALUE && this > whole.milliseconds) whole + 1 else whole
}
