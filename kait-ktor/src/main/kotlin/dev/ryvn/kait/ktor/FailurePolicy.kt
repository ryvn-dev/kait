@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException

/** A provider failure that can pass: a rate limit, or a provider error with no status or one of 500 or more. */
internal fun transientProvider(error: Throwable): Boolean =
    error is RateLimitException || (error is ProviderException && error.statusCode.let { it == null || it >= 500 })

/**
 * Whether the turn that failed with [error] kept its state, so a resume goes on from it; any other failure finished
 * the turn. The agent runtime decides that and this module does not depend on it, so this is a copy of its rule that
 * FailurePolicyParityTest runs beside the runtime over the same failures.
 */
internal fun keepsTurn(error: Throwable): Boolean =
    error is CancellationException || error is KaitTimeoutException || error is ExecutionConflictException ||
        error is UnknownToolOutcomeException || error is ConversationVersionConflictException || transientProvider(error)
