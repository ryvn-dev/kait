@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import kotlinx.coroutines.CancellationException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/**
 * [FailureRules.keepsTurn], and true as well for code the run called that was cut off by its own time limit
 * ([CutOffException]), a type only this runtime has. A store call that throws another type keeps the turn too, which
 * its [StoreFailures] know and the type cannot say.
 */
internal fun keepsTurn(error: Throwable): Boolean = error is CutOffException || FailureRules.keepsTurn(error)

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
 * socket timeout. So is an interrupted thread, which was asked to stop. Model and tool retries never repeat such a
 * failure, whatever wraps it.
 */
internal fun retryVetoed(error: Throwable): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        if (current is ProtocolException || current is SSLPeerUnverifiedException || current is CertificateException ||
            (current is InterruptedIOException && current !is SocketTimeoutException) ||
            current is InterruptedException || current is ClosedByInterruptException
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
