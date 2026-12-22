package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * The model calls and tools running under one time limit of a run, so that its timeout can name what it cut off. A
 * call is listed with every limit around it, and leaves the list when it ends, unless the limit [expired] before that.
 */
internal class RunningCalls(
    private val enclosing: RunningCalls?,
    private val expired: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunningCalls>

    class Call(val text: String)

    private val calls = LinkedHashSet<Call>()

    fun started(call: Call) {
        synchronized(calls) { if (!expired()) calls += call }
        enclosing?.started(call)
    }

    fun ended(call: Call) {
        synchronized(calls) { if (!expired()) calls -= call }
        enclosing?.ended(call)
    }

    /** The timeout of the run whose [limit] this is, naming the call that had been running the longest, if any. */
    @OptIn(ExperimentalKaitApi::class)
    fun timeout(limit: Duration): KaitTimeoutException {
        val timeout = KaitTimeoutException(limit)
        val oldest = synchronized(calls) { calls.firstOrNull() } ?: return timeout
        return timeout.withStillRunning(oldest.text)
    }
}

internal const val MODEL_CALL_RUNNING: String =
    "a model call was still running (modelCallTimeout in createAgent { } bounds each provider request, on a stream " +
        "each wait for a chunk)"

internal fun toolRunning(name: String): String =
    "tool '$name' was still running (toolCallTimeout in createAgent { } bounds each attempt of a tool, as does a time " +
        "limit inside the tool)"

/** Runs [block], listed as [text] with the time limits around it while it runs. */
internal suspend fun <T> whileRunning(text: String, block: suspend () -> T): T {
    val running = currentCoroutineContext()[RunningCalls] ?: return block()
    val call = RunningCalls.Call(text)
    running.started(call)
    try {
        return block()
    } finally {
        running.ended(call)
    }
}
