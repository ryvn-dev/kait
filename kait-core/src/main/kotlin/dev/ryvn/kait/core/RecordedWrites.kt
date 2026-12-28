package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.WriteOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import java.time.Duration
import java.util.concurrent.Callable
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.toKotlinDuration

/**
 * Experimental: [recordedWrite] and `runScope` on [store] for Java and for other code that blocks. From Kotlin, call the
 * suspending functions.
 *
 * ```java
 * var writes = new RecordedWrites(store);
 * WriteOutcome<String> outcome = writes.write(
 *     "refund-42", "refund", "42: 1900 cents",
 *     key -> payments.refund("42", 1900, key),
 *     key -> payments.find(key));
 * ```
 *
 * Each call blocks its thread until it ended, and the code you pass runs on a second one meanwhile. What the caller's thread
 * holds, such as an open transaction, is not there. That code may throw checked exceptions. When the timeout passes, its thread
 * is interrupted, and the call goes on once the code returned. An interrupt of the calling thread ends the call with
 * [InterruptedException]; a write that had begun is then unknown, and the next call asks for it. Answers are strings: keep
 * JSON in them when there is more to keep.
 *
 * [write] makes an outcome of what its code throws. [runScope] and the steps in it throw it on, so they declare [Exception], as
 * [Steps] does: catch the class you wait for around the call.
 */
@ExperimentalKaitApi
public class RecordedWrites(private val store: ExecutionStore) {
    /** The code that makes a write. */
    @ExperimentalKaitApi
    public fun interface Write {
        /**
         * Makes the write under the idempotency key [key] and returns the other system's answer. Throw `ToolException` only
         * when nothing took effect; any other exception leaves that open.
         */
        @Throws(Exception::class)
        public fun write(key: String): String
    }

    /** The code that asks the other system for a write. */
    @ExperimentalKaitApi
    public fun interface Find {
        /** Returns the other system's answer to the write made under [key], or null when it knows of none. */
        @Throws(Exception::class)
        public fun find(key: String): String?
    }

    /** The code of a run scope. */
    @ExperimentalKaitApi
    public fun interface Steps<out R> {
        /** Does the work of the run with the steps of [scope]. */
        @Throws(Exception::class)
        public fun run(scope: Scope): R
    }

    /**
     * Experimental: [recordedWrite] for code that blocks, without a way to ask for the write and with two minutes for it. A
     * write whose outcome nobody knows stays [WriteOutcome.Unknown] until you reconcile it; pass a [Find] to have it asked for.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [runId] is the id of the business operation, never of a request or a tool call; [boundTo] says what the write is about.
     */
    @Throws(InterruptedException::class)
    public fun write(runId: String, id: String, boundTo: String, write: Write): WriteOutcome<String> =
        write(runId, id, boundTo, write, null, DEFAULT_TIMEOUT)

    /**
     * Experimental: [recordedWrite] for code that blocks, with two minutes for the write. [find] is asked when nobody knows
     * whether the write happened, and what it finds is recorded; otherwise the outcome is [WriteOutcome.Unknown].
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [runId] is the id of the business operation, never of a request or a tool call; [boundTo] says what the write is about.
     */
    @Throws(InterruptedException::class)
    public fun write(runId: String, id: String, boundTo: String, write: Write, find: Find?): WriteOutcome<String> =
        write(runId, id, boundTo, write, find, DEFAULT_TIMEOUT)

    /**
     * Experimental: [recordedWrite] for code that blocks, with every rule and outcome it has. [timeout] bounds [write], and
     * [find] once more; [find] may be null. A write that nobody can settle is [WriteOutcome.Unknown].
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [runId] is the id of the business operation, never of a request or a tool call; [boundTo] says what the write is about.
     */
    @Throws(InterruptedException::class)
    public fun write(runId: String, id: String, boundTo: String, write: Write, find: Find?, timeout: Duration): WriteOutcome<String> =
        waiting {
            store.recordedWrite<String>(
                runId, id, boundTo, timeout.toKotlinDuration(),
                find = find?.let { ask -> { key -> blocking { ask.find(key) } } },
            ) { key -> blocking { write.write(key) } }
        }

    /**
     * Experimental: `runScope` of an execution store for code that blocks: several recorded steps in one run, within two
     * minutes. The run stays open when [steps] returned; end it with [finishRun]. What [steps] throws is thrown here.
     */
    @Throws(Exception::class)
    public fun <R> runScope(runId: String, steps: Steps<R>): R = runScope(runId, steps, DEFAULT_TIMEOUT)

    /** Experimental: `runScope` for code that blocks, bounded by [timeout]. The run stays open; end it with [finishRun]. */
    @Throws(Exception::class)
    public fun <R> runScope(runId: String, steps: Steps<R>, timeout: Duration): R = waiting {
        store.runScope(runId, timeout.toKotlinDuration()) {
            val scope = Scope(this)
            blocking { steps.run(scope) }
        }
    }

    /** Experimental: marks run [runId] finished, as the `finishRun` of an execution store does, so that the store may prune it. */
    @Throws(InterruptedException::class)
    public fun finishRun(runId: String): Unit = waiting { store.finishRun(runId) }

    /**
     * Experimental: the steps of a [StoreRunScope] for code that blocks. Use it on the thread that runs [Steps.run], or on the
     * one that runs a step.
     */
    @ExperimentalKaitApi
    public class Scope internal constructor(private val scope: StoreRunScope) {
        /** The id this scope was opened with. */
        public val runId: String get() = scope.runId

        /**
         * Experimental: [StoreRunScope.durableStep], whose answer is a string. A [block] that fails without saying whether its
         * effect happened leaves the outcome unknown (KAIT-E123).
         * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
         */
        @Throws(Exception::class)
        public fun durableStep(id: String, version: Int, boundTo: String, block: Callable<String>): String =
            waiting { scope.durableStep<String>(id, version, boundTo) { blocking { block.call() } } }

        /** Experimental: [StoreRunScope.readStep], whose answer is a string: [block] may run again until it has an end. */
        @Throws(Exception::class)
        public fun readStep(id: String, version: Int, boundTo: String, block: Callable<String>): String =
            waiting { scope.readStep<String>(id, version, boundTo) { blocking { block.call() } } }

        /** Experimental: [StoreRunScope.withDeadline]: throws KAIT-E103 when [block] had not ended within [timeout]. */
        @Throws(Exception::class)
        public fun <R> withDeadline(timeout: Duration, block: Callable<R>): R =
            waiting { scope.withDeadline(timeout.toKotlinDuration()) { blocking { block.call() } } }
    }

    private companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(2)
    }
}

/**
 * The threads that blocking code runs on, apart from its caller's, so that a time limit can interrupt it. Their number has no
 * bound of its own: each stands for a caller that waits, and one that waited for a free thread here could wait for itself.
 */
private val blockingThreads = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)

/** The coroutine whose blocking code this thread runs, so that a call made by that code goes on in it: its lease, step and limits. */
private val around = ThreadLocal<CoroutineContext>()

private suspend fun <T> blocking(code: () -> T): T {
    val context = currentCoroutineContext()
    return runInterruptible(blockingThreads) {
        val before = around.get()
        around.set(context)
        try {
            code()
        } finally {
            if (before == null) around.remove() else around.set(before)
        }
    }
}

internal fun <T> waiting(call: suspend () -> T): T =
    runBlocking((around.get() ?: EmptyCoroutineContext).minusKey(ContinuationInterceptor)) { call() }
