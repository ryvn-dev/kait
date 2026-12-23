@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.StepKey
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

    /** A call that says [text] of itself while it runs; [write] says how to find a write whose outcome is not known. */
    class Call(val text: String, val write: RunningWrite? = null)

    private val calls = LinkedHashSet<Call>()

    fun started(call: Call) {
        synchronized(calls) { if (!expired()) calls += call }
        enclosing?.started(call)
    }

    fun ended(call: Call) {
        synchronized(calls) { if (!expired()) calls -= call }
        enclosing?.ended(call)
    }

    /**
     * Notes that [write] ended and whether its end was [recorded] in its step: then it leaves the list though the limit
     * has expired, and otherwise every limit that has expired lists it.
     */
    fun ended(write: RunningWrite, recorded: Boolean) {
        synchronized(calls) {
            val listed = calls.filter { it.write != null && it.write.runId == write.runId && it.write.step == write.step }
            if (recorded) {
                calls -= listed.toSet()
            } else if (listed.none { it.write?.key == write.key } && expired()) {
                calls += Call("the end of tool '${write.tool}' was being recorded", write)
            }
        }
        enclosing?.ended(write, recorded)
    }

    /**
     * The timeout of the run whose [limit] this is, naming the call that had been running the longest, if any. A write
     * comes before any other call, and the message says of each one that was running that it may have taken effect.
     */
    fun timeout(limit: Duration): KaitTimeoutException {
        val timeout = KaitTimeoutException(limit)
        val cutOff = synchronized(calls) { calls.toList() }
        val named = cutOff.firstOrNull { it.write != null } ?: cutOff.firstOrNull() ?: return timeout
        return timeout.withStillRunning(named.text + unknownWrites(cutOff.mapNotNull { it.write }))
    }
}

/** A write tool's call that is running: [tool] with its idempotency [key], and the stored [step] of [runId] it is recorded in. */
internal class RunningWrite(val tool: String, val key: String, val runId: String, val step: StepKey?)

/** What a timeout says of the [writes] it cut off, after the call it names; empty without one. */
private fun unknownWrites(writes: List<RunningWrite>): String {
    if (writes.isEmpty()) return ""
    val listed = writes.joinToString("; ") { write ->
        "tool '${write.tool}' with idempotency key '${write.key}'" +
            (write.step?.let { ", in step '${it.id}' version ${it.version} of run '${write.runId}'" } ?: "")
    }
    val reconcile = if (writes.none { it.step != null }) {
        ""
    } else {
        ". A step whose outcome is not recorded is in loadRun(runId).outcomeUnknown: once its process has stopped, record what " +
            "the other system says with reconcileCompleted or reconcileFailed, then resume the run"
    }
    return ". A write was cut off, so its outcome is unknown and it may have taken effect: $listed. Do not repeat it " +
        "under another key; ask the other system by its idempotency key first$reconcile"
}

internal const val MODEL_CALL_RUNNING: String =
    "a model call was still running (modelCallTimeout in createAgent { } bounds each provider request, on a stream " +
        "each wait for a chunk)"

internal fun toolRunning(name: String): String =
    "tool '$name' was still running (toolCallTimeout in createAgent { } bounds each attempt of a tool, as does a time " +
        "limit inside the tool)"

/** Runs [block], listed as [text], and as [write] when it is one, with the time limits around it while it runs. */
internal suspend fun <T> whileRunning(text: String, write: RunningWrite? = null, block: suspend () -> T): T {
    val running = currentCoroutineContext()[RunningCalls] ?: return block()
    val call = RunningCalls.Call(text, write)
    running.started(call)
    try {
        return block()
    } finally {
        running.ended(call)
    }
}
