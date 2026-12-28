package dev.ryvn.kait

/**
 * An [ExecutionStore] that lets one worker at a time hold a run under a lease, so that another worker can continue a
 * run whose worker stopped without running a started step twice.
 *
 * - [withRunLease] takes the run's lease for this worker, runs the block, and gives the lease up when the block ends.
 *   A lease lasts 30 seconds on the store's time and is renewed every 10 seconds while the block runs; a worker that
 *   stops renewing loses it 30 seconds after its last renewal, and another worker may then take it.
 * - Each lease of a run has its own number, one higher than the last. A step records the number of the lease it was
 *   started under; a step another lease left [StepRecord.Started] is never started or entered again, and `durableStep`
 *   reports it as [ExecutionConflictReason.StepOutcomeUnknown], even while a later lease is live.
 * - A run created inside [withRunLease] is leased for good: every change to it, from [saveRun] to [requestApproval],
 *   is accepted only from a coroutine of a live lease of it, and a change from anywhere else, or after the lease ended,
 *   conflicts with [ExecutionConflictReason.StaleVersion], even one identical to a recorded outcome. A worker that lost
 *   its lease records nothing. A run created outside any lease keeps the behaviour of [ExecutionStore] and cannot be
 *   leased, so a run is never shared by a worker that checks leases and one that does not.
 * - Approval decisions need no lease: [decideApproval] and [approveWithArguments] stay open to approvers outside the
 *   run. Reads ([loadRun], [listResumableRuns], [loadApproval]) need none either.
 * - A lease cannot stop a request a worker already sent: a call that left the worker before its lease ended may still
 *   take effect after another worker took over. Reconcile a started step by its idempotency key with the other system.
 *
 * To reconcile a step another lease left started, take the lease and record what the other system confirmed with
 * [completeStep] or [failStep] inside it. A step whose intent names a lease of its own (`leaseUntil`) may take effect until
 * that ends, so the store refuses [failStep] with [ExecutionConflictReason.StepRunning] and that time before it, and
 * accepts [completeStep] at any time.
 *
 * The runtime finds this interface with an `is` check on the store it was given. A store that wraps one and does not
 * implement it itself, as `class Mine(inner: ExecutionStore) : ExecutionStore by inner` does not, turns the leases off
 * without an error, and two workers can then run the same write: implement it and forward to the wrapped store
 * (docs/stores.md, "Wrapping a store").
 */
@ExperimentalKaitApi
public interface RunLeases : ExecutionStore {
    /**
     * Runs [block] while this worker holds the lease of run [runId], and returns its result. It takes the lease, which
     * may reserve [runId] before the run is created, renews it every 10 seconds while [block] runs, cancels [block] when
     * a renewal has not succeeded for 29 seconds, and gives the lease up when [block] ends, never after another worker
     * took it. Only coroutines of [block] may change the run, and only until the lease is given up or lost.
     *
     * Throws [ExecutionConflictException] (KAIT-E126) with [ExecutionConflictReason.StepRunning] while another worker
     * holds a live lease of the run, with the end of that lease in [ExecutionConflictException.leaseUntil] when the store
     * read it, [ExecutionConflictReason.RunFinished] for a finished run,
     * [ExecutionConflictReason.RunNotFound] for a leased run the store no longer has, and
     * [ExecutionConflictReason.StaleVersion] for a run created outside any lease, or when the lease was lost while
     * [block] ran; in that case [block] was cancelled, the steps it started stay started, and the renewal failure is
     * attached as a suppressed exception. A cancelled caller gets its cancellation. A call for the same run inside
     * [block] runs its block under the same lease.
     */
    @ExperimentalKaitApi
    public suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T

    /**
     * Returns normally when the calling coroutine runs under a live lease of [runId] from this store, or when [runId]
     * was created outside any lease; throws [ExecutionConflictException] (KAIT-E126,
     * [ExecutionConflictReason.StaleVersion]) for a leased run otherwise, and the coroutine's
     * [kotlinx.coroutines.CancellationException] when it was cancelled. Call it before an effect a store write does not
     * guard, such as a call to another system, so a worker that lost its lease does not make it.
     */
    @ExperimentalKaitApi
    public suspend fun checkRunLease(runId: String)
}
