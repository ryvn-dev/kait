@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ReadStepNotStoredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The most branches one [readChildren] call starts. */
internal const val MAX_CHILDREN: Int = 16

/** How long [readChildren] waits for a cancelled branch to end. */
internal val CANCELLED_BRANCH_WAIT: Duration = 10.seconds

/**
 * Experimental: asks several read-only branches at once and keeps their answers in the execution store. It is built
 * from [KaitRunScope.readStep] alone: each branch is the read step `<id>/<key>` at [version], and the keys that were
 * kept are the read step [id], all bound to [boundTo], the input the answers are for. So it needs a scope opened with
 * an execution store, and every rule of a read step holds for a branch.
 *
 * What is returned are the kept answers by key, in the order of [children], by [keep]:
 * - [Keep.All]: every answer. The first branch that fails cancels the others and its failure is thrown.
 * - [Keep.first]: the first n answers; the other branches are cancelled. A failure is passed over while n answers can
 *   still arrive; once they cannot, the first failure is thrown with the later ones suppressed.
 * - [Keep.atLeast]: every answer there is when all branches ended or [timeout] came, when there are n; it fails as
 *   [Keep.first] does.
 *
 * [timeout] bounds the whole call; null leaves that to the scope's own deadline. When it comes before [keep] is met,
 * [KaitTimeoutException] (KAIT-E103) is thrown and names the branches that were still running.
 *
 * No branch writes: a write tool, a child agent or a durable step called in a branch, at any depth, is refused with
 * KAIT-E146 before it runs. When that refusal ends a branch, every branch is cancelled and it is thrown, whatever
 * [keep] says; a branch that was cancelled before it came to its write did not write either. An effect of the
 * branch's own code, and a coroutine without the branch's context, are not seen.
 *
 * Every branch has ended when this returns or throws. A cancelled branch is waited for; one that has not ended 10
 * seconds after it was cancelled makes the call throw KAIT-E103 naming it, and no kept keys are stored. Such a branch
 * can hold up the wait itself when it blocks the caller's only thread.
 *
 * A later entry: with the kept keys stored, they and their answers are returned and no block runs. Without them, each
 * branch whose answer is stored returns it and counts before any branch that has to run, in the order of [children];
 * only the others run, from their beginning, and a model they ask is paid again. A branch that threw `ToolException`
 * is stored as failed for good and fails later entries with KAIT-E148. Two workers on one run without a run lease may
 * both run branches: one stores its keys, and the other returns those keys or throws KAIT-E147 or KAIT-E126
 * (`StaleVersion`, or `StepRunning` in the same process); it never returns other keys. A branch that is told the run
 * moved on (`StaleVersion`) ends the call with that error at once, whatever [keep] says: the other branches are
 * cancelled and none is waited for.
 *
 * The answers are of one type [T] that kotlinx.serialization can store, and what is returned is always what the store
 * holds, read back: a field that is not stored is not returned on the first entry either. Write the pairs in the call;
 * a branch kept in a variable needs the type `Pair<String, suspend () -> T>`.
 *
 * Refused with [KaitConfigurationException] KAIT-E239 before any branch runs: no branch, more than 16, a blank key, a
 * key that holds `/`, two branches with one key, an n of [keep] below 1 or above the number of branches, or a [T]
 * without a serializer or with an interface or open class in it. A value its serializer cannot encode, such as
 * `Double.NaN`, shows only when its branch ended: that branch is stored as failed with KAIT-E132.
 */
@ExperimentalKaitApi
public suspend inline fun <reified T> KaitRunScope<*>.readChildren(
    id: String,
    version: Int,
    boundTo: String,
    vararg children: Pair<String, suspend () -> T>,
    keep: Keep = Keep.All,
    timeout: Duration? = null,
): Map<String, T> {
    val serializer = try {
        serializer<T>()
    } catch (e: SerializationException) {
        throw noSerializer(id, e)
    }
    return readChildrenWith(id, version, boundTo, serializer, children.toList(), keep, timeout)
}

/** What [readChildren] does once the serializer of its answers is known. */
@PublishedApi
internal suspend fun <T> KaitRunScope<*>.readChildrenWith(
    id: String,
    version: Int,
    boundTo: String,
    serializer: KSerializer<T>,
    children: List<Pair<String, suspend () -> T>>,
    keep: Keep,
    timeout: Duration?,
): Map<String, T> {
    refuseUnlessCallable(id, children.map { it.first }, keep)
    refuseUnlessStorable(id, serializer.descriptor)
    val bound = JsonPrimitive(boundTo)
    val keysSerializer = ListSerializer(String.serializer())
    val join = Join(this, id, version, bound, serializer, children, keep, timeout)
    var joined: List<String>? = null
    val kept = try {
        readStep(id, version, bound, keysSerializer) { join.run().also { joined = it } }
    } catch (notStored: ReadStepNotStoredException) {
        // Another worker may have stored its keys first: its row is returned, else ours is stored or the refusal stands.
        val ours = joined ?: throw notStored
        readStep(id, version, bound, keysSerializer) { ours }
    }
    val order = children.map { it.first }
    return kept.sortedBy(order::indexOf).associateWith { key ->
        readStep("$id/$key", version, bound, serializer) {
            throw IllegalStateException("The answer of branch '$key' of readChildren '$id' is named as kept and is not stored.")
        }
    }
}

/** KAIT-E239: the answer type of readChildren [id] has no serializer, so nothing was asked. */
@PublishedApi
internal fun noSerializer(id: String, cause: SerializationException): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E239",
    "readChildren '$id' cannot store its answers, so no branch was asked: ${cause.message?.lineSequence()?.first()} " +
        "Return a type kotlinx.serialization can store from every branch, such as String or a class marked @Serializable; " +
        "branches that return different types are read as their common supertype, so give them one type.",
    cause,
)

private fun refused(id: String, problem: String, fix: String): KaitConfigurationException =
    KaitConfigurationException("KAIT-E239", "readChildren '$id' $problem, so no branch was asked and nothing was stored. $fix")

/**
 * Refuses an answer type that holds an interface or an open class: the store's JSON knows none of its subclasses, so
 * the answer could not be stored, and that would show only after the branch was asked.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun refuseUnlessStorable(id: String, answer: SerialDescriptor, seen: MutableSet<String> = mutableSetOf()) {
    if (!seen.add(answer.serialName)) return
    if (answer.kind == PolymorphicKind.OPEN) {
        throw refused(
            id, "cannot store its answers: ${answer.serialName} is an interface or an open class, and its subclasses are not known to the store",
            "Return a class marked @Serializable, a sealed class of such classes, or a String.",
        )
    }
    for (index in 0 until answer.elementsCount) refuseUnlessStorable(id, answer.getElementDescriptor(index), seen)
}

private fun refuseUnlessCallable(id: String, keys: List<String>, keep: Keep) {
    if (keys.isEmpty()) throw refused(id, "has no branches", "Pass one \"key\" to { ... } pair for each branch.")
    if (keys.size > MAX_CHILDREN) {
        throw refused(id, "has ${keys.size} branches and starts at most $MAX_CHILDREN at once", "Ask them in several calls, each with its own id.")
    }
    keys.firstOrNull { it.isBlank() }?.let { throw refused(id, "has a branch with a blank key", "Give each branch a key that names it.") }
    keys.firstOrNull { '/' in it }?.let {
        throw refused(id, "has the key '$it', and a key holds no '/'", "The answer is stored as step '$id/<key>': use a key without a slash.")
    }
    keys.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.let {
        throw refused(id, "has two branches with one key: '${it.key}' is the key of two", "Give each branch its own key; an answer is stored under it.")
    }
    val n = when (keep) {
        Keep.All -> return
        is Keep.First -> keep.n
        is Keep.AtLeast -> keep.n
    }
    if (n !in 1..keys.size) {
        throw refused(id, "was called with $keep and has ${keys.size} branch${if (keys.size == 1) "" else "es"}", "Pass a number from 1 to ${keys.size}.")
    }
}

/** One run of the branches of a readChildren call, inside the read step that stores its kept keys. */
private class Join<T>(
    private val scope: KaitRunScope<*>,
    private val id: String,
    private val version: Int,
    private val bound: JsonPrimitive,
    private val serializer: KSerializer<T>,
    private val children: List<Pair<String, suspend () -> T>>,
    private val keep: Keep,
    private val timeout: Duration?,
) {
    private sealed class Signal(val key: String) {
        class Entered(key: String) : Signal(key)

        class Answered(key: String) : Signal(key)

        class Failed(key: String, val failure: Throwable) : Signal(key)
    }

    private sealed class Verdict {
        class Kept(val keys: List<String>) : Verdict()

        class Failed(val failure: Throwable) : Verdict()
    }

    private val order = children.map { it.first }
    private val answered = mutableListOf<String>()
    private val failed = mutableListOf<Throwable>()
    private val pending = order.toMutableSet()

    suspend fun run(): List<String> {
        val context = currentCoroutineContext()
        val branches = CoroutineScope(context.minusKey(Job) + SupervisorJob())
        val signals = Channel<Signal>(Channel.UNLIMITED)
        val begin = CompletableDeferred<Unit>()
        val jobs = children.associate { (key, block) -> key to branches.launch { signals.send(branch(key, block, begin, signals)) } }
        var verdict: Verdict? = null
        try {
            verdict = decide(signals, begin)
        } finally {
            jobs.values.forEach { it.cancel() }
            val ended = withContext(NonCancellable) { withTimeoutOrNull(CANCELLED_BRANCH_WAIT) { jobs.values.joinAll() } } != null
            if (!ended && verdict != null) {
                val running = jobs.filterValues { !it.isCompleted }.keys
                throw KaitTimeoutException(CANCELLED_BRANCH_WAIT).withBound(
                    "The wait of readChildren '$id' for its cancelled branches",
                    "${named(running).replaceFirstChar(Char::uppercase)} had not ended, so the kept keys were not stored. " +
                        "A branch must end when it is cancelled: do not catch CancellationException in it, and keep blocking work off the caller's thread.",
                )
            }
        }
        return when (val end = checkNotNull(verdict)) {
            is Verdict.Kept -> end.keys
            is Verdict.Failed -> throw end.failure
        }
    }

    /** Runs or reads back one branch; its block waits for [begin], so every stored answer is known before any block runs. */
    private suspend fun branch(key: String, block: suspend () -> T, begin: CompletableDeferred<Unit>, signals: Channel<Signal>): Signal {
        var answer: Result<T>? = null
        val ask: suspend KaitRunScope<*>.() -> T = {
            signals.send(Signal.Entered(key))
            begin.await()
            block().also { answer = Result.success(it) }
        }
        return try {
            try {
                scope.readStep("$id/$key", version, bound, serializer, block = ask)
            } catch (notStored: ReadStepNotStoredException) {
                // Another worker may have stored this branch first: its answer is returned, never a second asking.
                val ours = answer ?: throw notStored
                scope.readStep("$id/$key", version, bound, serializer) { ours.getOrThrow() }
            }
            Signal.Answered(key)
        } catch (e: Throwable) {
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            Signal.Failed(key, e)
        }
    }

    private suspend fun decide(signals: Channel<Signal>, begin: CompletableDeferred<Unit>): Verdict {
        val stored = withTimeoutOrNull(timeout ?: Duration.INFINITE) {
            val unknown = order.toMutableSet()
            while (unknown.isNotEmpty()) {
                val signal = signals.receive()
                unknown -= signal.key
                if (signal !is Signal.Entered) note(signal)
            }
            // Stored answers count in the order of the arguments, before any branch that has to run.
            answered.sortBy(order::indexOf)
            verdict() ?: run {
                begin.complete(Unit)
                var live: Verdict? = null
                while (live == null) {
                    val signal = signals.receive()
                    if (signal !is Signal.Entered) note(signal)
                    live = verdict()
                }
                live
            }
        }
        return stored ?: atTimeout()
    }

    private fun note(signal: Signal) {
        pending -= signal.key
        when (signal) {
            is Signal.Answered -> answered += signal.key
            is Signal.Failed -> failed += signal.failure
            is Signal.Entered -> Unit
        }
    }

    private fun verdict(): Verdict? {
        failed.firstOrNull { (it as? KaitConfigurationException)?.code == "KAIT-E146" }?.let { return Verdict.Failed(it) }
        // Told that another worker moved the run on, this one stores no further answer: it does not wait for one.
        failed.firstOrNull { (it as? ExecutionConflictException)?.reason == ExecutionConflictReason.StaleVersion }?.let { return Verdict.Failed(it) }
        val needed = when (keep) {
            Keep.All -> order.size
            is Keep.First -> keep.n
            is Keep.AtLeast -> keep.n
        }
        return when {
            answered.size + pending.size < needed -> Verdict.Failed(firstFailure())
            keep is Keep.First && answered.size >= needed -> Verdict.Kept(answered.take(needed))
            pending.isEmpty() -> Verdict.Kept(answered.toList())
            else -> null
        }
    }

    private fun atTimeout(): Verdict {
        if (keep is Keep.AtLeast && answered.size >= keep.n) return Verdict.Kept(answered.toList())
        val limit = timeout ?: Duration.INFINITE
        return Verdict.Failed(
            KaitTimeoutException(limit).withBound(
                "readChildren '$id'",
                "${named(pending).replaceFirstChar(Char::uppercase)} ${if (pending.size == 1) "was" else "were"} still running. " +
                    "Raise the timeout argument of readChildren, or pass Keep.atLeast(n) to go on with the answers there are.",
            ),
        )
    }

    /**
     * The first failure, with the later ones suppressed into it. With coroutine stack traces recovered, as under `-ea`, a
     * failure that crossed a coroutine is a copy whose cause is the one thrown, and the next crossing copies that cause
     * again: so the later failures go to the one thrown as well.
     */
    private fun firstFailure(): Throwable {
        val first = failed.first()
        val thrown = generateSequence(first) { copy -> copy.cause?.takeIf { it.javaClass == copy.javaClass && it.message == copy.message } }.last()
        for (later in failed.drop(1)) {
            first.addSuppressed(later)
            if (thrown !== first) thrown.addSuppressed(later)
        }
        return first
    }

    private fun named(keys: Collection<String>): String =
        (if (keys.size == 1) "branch " else "branches ") + keys.sortedBy(order::indexOf).joinToString { "'$it'" }
}
