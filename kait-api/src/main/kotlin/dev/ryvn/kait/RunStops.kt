package dev.ryvn.kait

import java.time.Instant

/**
 * Experimental: an [ExecutionStore] that takes a request to stop a run from anyone who has the run's id, also while a worker
 * runs it. `stopRun` of kait-core asks for a stop and says what the run did; this is what it asks the store for.
 *
 * - A request is stored beside the run in one change of its own. It needs no lease and leaves the run's version alone, as an
 *   approval decision does, so it never makes a worker's next write fail.
 * - The first request stays: asking again returns it and stores nothing. Two requests replace one that is there: a request
 *   to finish the run replaces one that is resumable, and any request replaces a resumable one the run has
 *   [seen][StopRequest.seen].
 * - Once a request is stored, [startStep] refuses every step of the run with [ExecutionConflictReason.StopRequested], in the
 *   change that would have recorded the start, until a resumable request was seen; one that finishes the run is never over.
 *   A step that has started is not touched: its end is recorded as always. The end of a read, which has no start, is too.
 * - A request is seen by the [saveRun] whose state has its id at `stop.id`, in the same change. A resumable one is seen by
 *   any [saveRun] with [RunStatus.Waiting] as well, and at once when the run is waiting already: such a run is at rest.
 * - The store records `run.stopRequested` with its `ending` where it keeps [RunRecords]. Who asked and why are in no event.
 *
 * The runtime finds this interface with an `is` check on the store it was given. A store that wraps one and does not
 * implement it itself, as `class Mine(inner: ExecutionStore) : ExecutionStore by inner` does not, takes no request, and its
 * agent never looks for one: a request another process stored then refuses the run's next step only, with
 * [ExecutionConflictReason.StopRequested]. Implement it and forward to the wrapped store (docs/stores.md, "Wrapping a store").
 */
@ExperimentalKaitApi
public interface RunStops : ExecutionStore {
    /**
     * Experimental: stores the request of [by] to stop run [runId], and returns the request the run has after it: this one,
     * or the one that was there and stays. With [resumable] the run stops at its next safe point and can be resumed;
     * without it, the run is finished there.
     *
     * [reason] is kept with the request and is for people: no event and no model sees it. A blank [by], and a [reason] that is
     * blank, longer than [StopRequest.MAX_REASON_LENGTH] characters or holds a control character, a line break included, throw
     * IllegalArgumentException. A finished run that has no request throws [ExecutionConflictException] with
     * [ExecutionConflictReason.RunFinished], and a run the store does not have one with [ExecutionConflictReason.RunNotFound].
     */
    @ExperimentalKaitApi
    public suspend fun requestStop(runId: String, by: String, reason: String? = null, resumable: Boolean = false): StopRequest

    /** Experimental: the request to stop run [runId], also once the run is finished; null when it has none or the store has no such run. */
    @ExperimentalKaitApi
    public suspend fun stopRequest(runId: String): StopRequest?
}

/**
 * Experimental: a stored request to stop a run ([RunStops]). It says what was asked for, not that the run stopped: [seen] says
 * whether the run came to it, and `runStop` of kait-core what the run did. A plain class: changed copies come from the `with`
 * functions.
 */
@ExperimentalKaitApi
public class StopRequest(
    /** Random id of the request, by which the run's state says that it saw this one. */
    public val id: String,
    /** Who asked, such as the user id of the operator. */
    public val by: String,
    /** Why, in the words of the one who asked; null when they gave no reason. */
    public val reason: String?,
    /** Whether the run may be resumed after it stopped; false for a request that finishes it. */
    public val resumable: Boolean,
    /** When the store took the request, on its own time ([ExecutionStore.now]). */
    public val requestedAt: Instant,
    /** Whether the run saw the request and stopped for it. */
    public val seen: Boolean,
) {
    init {
        require(by.isNotBlank()) { "A request to stop a run needs who asks for it, such as the operator's user id." }
        require(reason == null || (reason.isNotBlank() && reason.length <= MAX_REASON_LENGTH && reason.none { it.isISOControl() })) {
            "The reason of a request to stop a run is text of 1 to $MAX_REASON_LENGTH characters on one line, with no control " +
                "characters; got ${reason?.length} characters. Leave it out, or shorten it and keep the rest in your own records."
        }
    }

    /** Returns a copy with [id] replaced. */
    public fun withId(id: String): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    /** Returns a copy with [by] replaced. */
    public fun withBy(by: String): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    /** Returns a copy with [reason] replaced. */
    public fun withReason(reason: String?): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    /** Returns a copy with [resumable] replaced. */
    public fun withResumable(resumable: Boolean): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    /** Returns a copy with [requestedAt] replaced. */
    public fun withRequestedAt(requestedAt: Instant): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    /** Returns a copy with [seen] replaced. */
    public fun withSeen(seen: Boolean): StopRequest = StopRequest(id, by, reason, resumable, requestedAt, seen)

    override fun equals(other: Any?): Boolean =
        other is StopRequest &&
            id == other.id &&
            by == other.by &&
            reason == other.reason &&
            resumable == other.resumable &&
            requestedAt == other.requestedAt &&
            seen == other.seen

    override fun hashCode(): Int = listOf(id, by, reason, resumable, requestedAt, seen).hashCode()

    override fun toString(): String =
        "StopRequest(id=$id, by=$by, reason=$reason, resumable=$resumable, requestedAt=$requestedAt, seen=$seen)"

    /** Holds the bound of a [reason]. */
    public companion object {
        /** Experimental: the longest [reason] a request takes, in characters. */
        @ExperimentalKaitApi
        public const val MAX_REASON_LENGTH: Int = 1000
    }
}
