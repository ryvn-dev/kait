package dev.ryvn.kait.ktor

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException

/**
 * A provider failure that can pass: a rate limit, or a provider error with no status, 408, 409 or one of 500 or more.
 * The agent runtime retries a model call and keeps a turn on the same rule; this module does not depend on the runtime, so
 * FailurePolicyParityTest runs both over the same failures.
 */
internal fun transientProvider(error: Throwable): Boolean =
    error is RateLimitException ||
        (error is ProviderException && error.statusCode.let { it == null || it == 408 || it == 409 || it >= 500 })
