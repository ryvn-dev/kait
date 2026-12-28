package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import io.ktor.client.HttpClientConfig
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a `callTimeout` can be. */
internal val CALL_TIMEOUTS: ClosedRange<Duration> = 1.milliseconds..24.hours

/** How much later than the longest call the HTTP client gives up, so that Kait's own limit always comes first. */
private val MARGIN: Duration = 15.seconds

/**
 * Raises the time limits of the HTTP client an MCP transport is built on, so that `callTimeout` is what ends a call:
 * `HttpClient { kaitMcpTimeouts(longest = 5.minutes) }`.
 *
 * Without it the client's engine can end a call first, after 15 seconds on Ktor's CIO engine. [longest] is the longest
 * `callTimeout` of the tools imported over this client, 60 seconds for an import without one, and from 1 millisecond to
 * 24 hours, else [KaitConfigurationException] (KAIT-E216). It installs Ktor's `HttpTimeout`, which takes the place of
 * the engine's limit, with a request and a socket timeout 15 seconds over [longest], so that a request to a server that
 * hangs still ends. A longer one set before this call is kept, and one set after it, or on a request, wins. The stream
 * for the server's own messages is closed when it is silent for that long, and the transport opens it again a second
 * later. Use this client for MCP only: every request of it gets these limits.
 */
@ExperimentalKaitApi
public fun HttpClientConfig<*>.kaitMcpTimeouts(longest: Duration) {
    if (longest !in CALL_TIMEOUTS) {
        throw KaitConfigurationException(
            "KAIT-E216",
            "kaitMcpTimeouts needs longest to be the longest callTimeout of this client's calls, from 1 millisecond to 24 " +
                "hours, but was $longest.",
        )
    }
    limitsOver(longest, MARGIN)
}

internal fun HttpClientConfig<*>.limitsOver(longest: Duration, margin: Duration) {
    val limit = (longest + margin).inWholeMilliseconds
    install(HttpTimeout) {
        requestTimeoutMillis = maxOf(requestTimeoutMillis ?: 0, limit)
        socketTimeoutMillis = maxOf(socketTimeoutMillis ?: 0, limit)
    }
}

/** Whether a time limit of the HTTP client is what ended the request: what Ktor throws at one is among the causes. */
internal fun Throwable.isHttpClientLimit(): Boolean =
    generateSequence(this) { it.cause }.take(10).any { it is HttpRequestTimeoutException || it is SocketTimeoutException }
