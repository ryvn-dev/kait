@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/**
 * A provider failure to retry: the provider's own answer ([ProviderException.shouldRetry]) when it gave one, else
 * whether the failure [canPass], as the official OpenAI clients decide it.
 */
internal fun transientProvider(error: Throwable): Boolean =
    (error as? ProviderException)?.shouldRetry ?: canPass(error)

/**
 * A provider failure that can pass: a rate limit, or a provider error with no status, a request timeout (408), a
 * conflict (409), a status of 500 or more, or a 429 the provider said not to retry now.
 */
private fun canPass(error: Throwable): Boolean =
    error is RateLimitException ||
        (error is ProviderException && error.statusCode.let { it == null || it == 408 || it == 409 || it >= 500 }) ||
        (error is ProviderException && error.statusCode == 429 && error.shouldRetry == false)

/**
 * A provider's refusal of the credentials (401) or of their rights (403), before any response was accepted: the same
 * request can succeed once the credentials are fixed, but sending it again now cannot, so it is never retried.
 */
internal fun credentialsRefused(error: Throwable): Boolean =
    error is ProviderException && (error.statusCode == 401 || error.statusCode == 403)

/**
 * True when a turn that failed with [error] keeps its state for a resume, a reconciler or the application: a
 * cancellation or timeout, a refused store change (KAIT-E126), a store that failed (KAIT-E143), a write whose outcome
 * is unknown (KAIT-E123), a conversation that moved on (KAIT-E124) or could not be saved (KAIT-E106), a read step whose
 * end the store did not take (KAIT-E147), a provider failure that is retried ([transientProvider]) or [canPass] later
 * though the provider said not to retry it now, or [credentialsRefused], which a resume after the credentials are fixed
 * goes on from. So does code the run called that was cut off by its own time limit ([CutOffException]). A store call
 * that throws another type keeps the turn too, which its [StoreFailures] know and the type cannot say. Any other failure
 * finishes the turn.
 * kait-ktor keeps a copy for its error bodies, without the cancellation its routes rethrow first; its
 * FailurePolicyParityTest runs both over the same failures.
 */
internal fun keepsTurn(error: Throwable): Boolean =
    error is CancellationException || error is CutOffException || error is KaitTimeoutException ||
        error is ExecutionConflictException || error is StoreConnectionException || error is UnknownToolOutcomeException ||
        error is ConversationVersionConflictException || error is CheckpointException ||
        error is ReadStepNotStoredException || transientProvider(error) || canPass(error) || credentialsRefused(error)

/**
 * True when [error] is a cancellation of something the current coroutine called and not of the coroutine itself, which
 * is still active: a time limit that code set for itself, or a job of its own that was cancelled. It is that code's
 * failure, while a cancellation of the run finds the run's own coroutine cancelled.
 */
internal suspend fun cancelledInside(error: Throwable): Boolean =
    error is CancellationException && currentCoroutineContext().isActive

/** What cancelled the current coroutine; null while it is active. */
internal suspend fun cancellation(): CancellationException? =
    try {
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) {
        e
    }

/**
 * What the run fails with when code it called was cut off by a time limit or a cancelled job of its own, [cause], while
 * nobody had cancelled the run. It is no cancellation, so the caller's coroutine does not take it for its own.
 */
internal class CutOffException(place: String, override val cause: CancellationException) : IllegalStateException(
    "$place was cut off by a time limit or a cancelled job of its own while nobody had cancelled the run, so the run " +
        "failed: ${cause.message}",
    cause,
)

/** [error], or the [CutOffException] of [place] when it is a cancellation of something [place] called and not of the run. */
internal suspend fun ownFailure(error: Throwable, place: String): Throwable =
    if (cancelledInside(error)) CutOffException(place, error as CancellationException) else error

/**
 * True when [error], or any cause of it, is a failure that sending the same request again does not fix: an HTTP
 * protocol violation, a certificate the peer or this host refused, or an interrupted read or write other than a
 * socket timeout. Model and tool retries never repeat such a failure, whatever wraps it.
 */
internal fun retryVetoed(error: Throwable): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        if (current is ProtocolException || current is SSLPeerUnverifiedException || current is CertificateException ||
            (current is InterruptedIOException && current !is SocketTimeoutException)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

/** This failure, the last, with those of the [earlier] attempts suppressed into it: each once, and never itself. */
internal fun <T : Throwable> T.after(earlier: List<Throwable>): T = apply {
    for (error in earlier) if (error !== this && suppressed.none { it === error }) addSuppressed(error)
}

/**
 * Errors the run must not turn into a tool result: the JVM is out of memory or broken, or a class failed to link.
 * A [StackOverflowError] has unwound by the time it is caught, so it is treated like any other failure.
 */
internal fun isFatal(error: Throwable): Boolean =
    (error is VirtualMachineError && error !is StackOverflowError) ||
        error is LinkageError ||
        error.javaClass.name == "java.lang.ThreadDeath"
