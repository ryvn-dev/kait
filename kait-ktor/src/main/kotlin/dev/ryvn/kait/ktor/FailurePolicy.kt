package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException

/**
 * A provider failure to retry: the provider's own answer when it gave one, else whether the failure [canPass]. The
 * agent runtime retries a model call and keeps a turn on the same rules; this module does not depend on the runtime, so
 * FailurePolicyParityTest runs both over the same failures.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun transientProvider(error: Throwable): Boolean =
    (error as? ProviderException)?.shouldRetry ?: canPass(error)

/**
 * A provider failure that can pass: a rate limit, or a provider error with no status, 408, 409, one of 500 or more, or
 * a 429 the provider said not to retry now.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun canPass(error: Throwable): Boolean =
    error is RateLimitException ||
        (error is ProviderException && error.statusCode.let { it == null || it == 408 || it == 409 || it >= 500 }) ||
        (error is ProviderException && error.statusCode == 429 && error.shouldRetry == false)
