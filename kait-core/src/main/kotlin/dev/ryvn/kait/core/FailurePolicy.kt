@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLPeerUnverifiedException

/** A provider failure that can pass: a rate limit, or a provider error with no status or one of 500 or more. */
internal fun transientProvider(error: Throwable): Boolean =
    error is RateLimitException || (error is ProviderException && error.statusCode.let { it == null || it >= 500 })

/**
 * A provider's refusal of the credentials (401) or of their rights (403), before any response was accepted: the same
 * request can succeed once the credentials are fixed, but sending it again now cannot, so it is never retried.
 */
internal fun credentialsRefused(error: Throwable): Boolean =
    error is ProviderException && (error.statusCode == 401 || error.statusCode == 403)

/**
 * True when a turn that failed with [error] keeps its state for a resume, a reconciler or the application: a
 * cancellation or timeout, a refused store change (KAIT-E126), a write whose outcome is unknown (KAIT-E123), a
 * conversation that moved on (KAIT-E124), a [transientProvider] failure, or [credentialsRefused], which a resume
 * after the credentials are fixed goes on from. Any other failure finishes the turn. kait-ktor keeps a copy for its
 * error bodies, without the cancellation its routes rethrow first; its FailurePolicyParityTest runs both over the
 * same failures.
 */
internal fun keepsTurn(error: Throwable): Boolean =
    error is CancellationException || error is KaitTimeoutException || error is ExecutionConflictException ||
        error is UnknownToolOutcomeException || error is ConversationVersionConflictException || transientProvider(error) ||
        credentialsRefused(error)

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

/**
 * Errors the run must not turn into a tool result: the JVM is out of memory or broken, or a class failed to link.
 * A [StackOverflowError] has unwound by the time it is caught, so it is treated like any other failure.
 */
internal fun isFatal(error: Throwable): Boolean =
    (error is VirtualMachineError && error !is StackOverflowError) ||
        error is LinkageError ||
        error.javaClass.name == "java.lang.ThreadDeath"
