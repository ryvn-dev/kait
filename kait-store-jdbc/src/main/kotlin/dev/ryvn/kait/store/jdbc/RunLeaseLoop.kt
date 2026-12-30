@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The fixed timing of a run lease and the source of its nonces; tests replace them, applications cannot. */
internal class LeaseTiming(
    val ttlMillis: Long = 30_000,
    val renewEvery: Duration = 10.seconds,
    val watchdog: Duration = 29.seconds,
    val cleanup: Duration = 2.seconds,
    val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    val newNonce: () -> String = { UUID.randomUUID().toString() },
)

/** One lease of a run: its number and its secret nonce, which never leaves the store and this process. */
internal class LeaseGrant(val runId: String, val epoch: Long, val nonce: String) {
    override fun toString(): String = "lease $epoch of run '$runId'"
}

/**
 * The lease a coroutine runs under, for [store] and [runId]; [parent] is the lease of an enclosing withRunLease for
 * another run or store. Coroutines that escape the lease's block keep it in their context, so it records whether it
 * is still [active] and until when its holder may count it live. The thread that runs such a coroutine carries it too, for
 * code that blocks there ([leaseOnThread]).
 */
internal class RunLeaseElement(
    val store: Any,
    val runId: String,
    val grant: LeaseGrant,
    private val parent: RunLeaseElement?,
    private val timing: LeaseTiming,
    renewedAt: ComparableTimeMark,
) : AbstractCoroutineContextElement(Key), ThreadContextElement<RunLeaseElement?> {
    @Volatile
    var active: Boolean = true

    private val lastRenewal = AtomicReference(renewedAt)

    fun renewed(startedAt: ComparableTimeMark) {
        lastRenewal.accumulateAndGet(startedAt) { a, b -> if (b > a) b else a }
    }

    val deadline: ComparableTimeMark get() = lastRenewal.get() + timing.watchdog

    val live: Boolean get() = active && deadline.hasNotPassedNow()

    fun find(store: Any, runId: String): RunLeaseElement? =
        if (this.store === store && this.runId == runId) this else parent?.find(store, runId)

    override fun updateThreadContext(context: CoroutineContext): RunLeaseElement? = leaseOnThread.get().also { leaseOnThread.set(this) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: RunLeaseElement?) {
        if (oldState == null) leaseOnThread.remove() else leaseOnThread.set(oldState)
    }

    companion object Key : CoroutineContext.Key<RunLeaseElement>
}

/** The lease of the coroutine that runs on this thread, for code that blocks in it and is no coroutine itself. */
internal val leaseOnThread = ThreadLocal<RunLeaseElement>()

/** The lease of [runId] from [store] in the calling coroutine's context, live or not; null when there is none. */
internal suspend fun leaseOf(store: Any, runId: String): RunLeaseElement? =
    currentCoroutineContext()[RunLeaseElement]?.find(store, runId)

/** The refusal of a change, or of a lease, for a run this coroutine holds no live lease of. */
internal fun noLiveLease(runId: String): ExecutionConflictException =
    ExecutionConflictException(runId, ExecutionConflictReason.StaleVersion)

/** The refusal of a lease while another worker holds a live one. */
internal fun leaseHeld(runId: String): ExecutionConflictException =
    ExecutionConflictException(runId, ExecutionConflictReason.StepRunning)

/**
 * The threads renewals run on, apart from the work they guard: a view of `Dispatchers.IO` has threads of its own, also while
 * that work blocks every other thread of the shared dispatchers.
 */
private val renewals = Dispatchers.IO.limitedParallelism(64, "kait-run-lease")

/**
 * Runs [block] under a lease of [runId] from [store]: [acquire] takes it with a nonce drawn before the lease's time
 * starts, since the first random value of a JVM can take seconds, and gives back what it took when it is cancelled;
 * [renew] extends it every [LeaseTiming.renewEvery] while [block] runs, on [renewals], so also when [block] holds its
 * caller's only thread; and [release] gives it up afterwards in bounded, non-cancellable cleanup. [block] is cancelled
 * when a renewal is refused, or when none succeeded for [LeaseTiming.watchdog]; the caller then gets [noLiveLease] with
 * the renewal failure suppressed, unless it was cancelled itself.
 */
internal suspend fun <T> runUnderLease(
    store: Any,
    runId: String,
    timing: LeaseTiming,
    acquire: suspend (runId: String, nonce: String) -> LeaseGrant,
    renew: suspend (LeaseGrant) -> Unit,
    release: suspend (LeaseGrant) -> Unit,
    block: suspend () -> T,
): T {
    require(runId.isNotEmpty()) { "runId must not be empty; pass the id of the run to lease." }
    val enclosing = leaseOf(store, runId)
    if (enclosing != null) {
        if (!enclosing.live) throw noLiveLease(runId)
        return block()
    }
    currentCoroutineContext().ensureActive()
    val nonce = timing.newNonce()
    val requested = timing.timeSource.markNow()
    val grant = acquire(runId, nonce)
    val element = RunLeaseElement(store, runId, grant, currentCoroutineContext()[RunLeaseElement], timing, requested)
    val lost = AtomicReference<Throwable?>(null)
    // What the last renewal failed with, null once one succeeded: it ends nothing by itself.
    val failedRenewal = AtomicReference<Throwable?>(null)
    var failure: Throwable? = null
    try {
        return coroutineScope {
            // Started last, by await: a block may hold this thread from its first line on.
            val body = async(element, CoroutineStart.LAZY) { block() }

            /** Renews once; false when the store refused, which ends the lease and cancels the block. */
            suspend fun renewOnce(): Boolean {
                val startedAt = timing.timeSource.markNow()
                try {
                    renew(grant)
                    element.renewed(startedAt)
                    failedRenewal.set(null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExecutionConflictException) {
                    failedRenewal.get()?.let(e::addSuppressed)
                    lost.set(e)
                    element.active = false
                    body.cancel()
                    return false
                } catch (e: Exception) {
                    failedRenewal.set(e)
                }
                return true
            }

            // Unconfined, so that the timers need no thread of the caller, and ending them when the block returns waits for no
            // other thread: under runTest such a wait would skip the test's time.
            val heartbeat = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                var next = requested + timing.renewEvery
                while (true) {
                    // Never longer than one interval, also when the worker's time source stands still, as a test's does.
                    delay((-next.elapsedNow()).coerceIn(Duration.ZERO, timing.renewEvery))
                    next += timing.renewEvery
                    if (!element.deadline.hasNotPassedNow()) return@launch
                    if (!withContext(renewals) { renewOnce() }) return@launch
                }
            }
            // Under runTest the caller's delays are skipped, and the store's clock may follow that time: the lease is renewed in
            // it too, on the test's thread, because the time would run on while another thread renews.
            val skippedTime = launch {
                while (element.live) {
                    val before = TimeSource.Monotonic.markNow()
                    delay(timing.renewEvery)
                    if (before.elapsedNow() < timing.renewEvery / 2 && !renewOnce()) return@launch
                }
            }
            val watchdog = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                while (true) {
                    val left = -element.deadline.elapsedNow()
                    if (!left.isPositive()) break
                    delay(left)
                }
                if (lost.get() == null) {
                    val cause = IllegalStateException(
                        "No renewal of the lease of run '$runId' succeeded for ${timing.watchdog}, so its work was cancelled.",
                    )
                    failedRenewal.get()?.let { cause.addSuppressed(it) }
                    lost.compareAndSet(null, cause)
                }
                element.active = false
                body.cancel()
            }
            try {
                body.await()
            } finally {
                heartbeat.cancel()
                skippedTime.cancel()
                watchdog.cancel()
            }
        }
    } catch (e: Throwable) {
        failure = e
        val cause = lost.get()
        if (cause != null && e is CancellationException && currentCoroutineContext().isActive) {
            failure = noLiveLease(runId).also { it.addSuppressed(cause) }
            throw failure
        }
        (cause ?: failedRenewal.get())?.let { if (e !== it) e.addSuppressed(it) }
        throw e
    } finally {
        element.active = false
        val released = giveBack(grant, timing, release)
        if (released != null) failure?.addSuppressed(released)
    }
}

/** Gives [grant] up with [release] in bounded, non-cancellable cleanup; returns what that failed with, or null. */
internal suspend fun giveBack(grant: LeaseGrant, timing: LeaseTiming, release: suspend (LeaseGrant) -> Unit): Exception? =
    withContext(NonCancellable) {
        withTimeoutOrNull(timing.cleanup) {
            try {
                release(grant)
                null
            } catch (e: Exception) {
                e
            }
        }
    }
