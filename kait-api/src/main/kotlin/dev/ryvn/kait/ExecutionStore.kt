package dev.ryvn.kait

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.time.Instant

/**
 * Durable record of a run, so a new process can resume it without re-running completed steps and without re-running
 * a write whose outcome is unknown.
 *
 * - Every change to a run (snapshot, step, approval request) is a compare-and-set on the run's one version and returns
 *   the next version, so a process holding a stale view records nothing after another process moved the run on
 *   ([ExecutionConflictException], KAIT-E126). Parallel steps in one process share that version and serialize their
 *   writes. Rejected: a version per step, which lets a stale process keep recording steps.
 * - [startStep] persists the intent before the external call and is never idempotent, because a successful start
 *   allows the call: a step that already has a record conflicts. A [StepRecord.Started] step has an unknown outcome
 *   until [completeStep] or [failStep] records what the application confirmed. Rejected: accepting a repeated identical
 *   start, which would let a resumed process make the call twice.
 * - A run has no owner or heartbeat: a [StepRecord.Started] step may belong to a process that is still running it, and
 *   the store does not tell that apart from one whose process stopped. Whoever records the step's outcome first wins
 *   and the other writer gets KAIT-E126, the owner included. A step `callAfterApproval` started carries an owner and
 *   a lease end (`owner`, `leaseUntil`, on the store's time) in its intent, written in the same [startStep]; the
 *   runtime calls the tool only while that lease is live, cancels a handler still running when it ends, and reports
 *   such a step to any other resumer as [ExecutionConflictReason.StepRunning] until it ends and as
 *   [ExecutionConflictReason.StepOutcomeUnknown] after. A step that is confirmed to have taken effect may be recorded
 *   with [completeStep] at any time. [failStep] says that it never will, so a reconciler calls it only when it knows
 *   that the owner is gone, after the step's lease ended, or after a time bound it chooses that exceeds its longest
 *   step, measured from [StepRecord.Started.startedAt] (docs/durable-steps.md, "Reconciling a started step"). For a
 *   run created under a run lease the store checks the step's lease itself ([RunLeases]); for any other it does not.
 * - [completeStep] and [failStep] with the identical payload succeed again and return the version that recorded it,
 *   whatever version is passed, because repeating them causes no effect; a different payload conflicts.
 * - Approval decisions are a compare-and-set on the approval's own state, not on the run version, because approvers act
 *   outside the run and never hold its version. Rejected: a decision that bumps the run version, which would fail the
 *   run's own next write for no reason.
 * - Payloads are JSON the store gives back as it took it. Kait's stores also read what the runtime wrote in one, such as
 *   an intent's tool and idempotency key, to find a step by it, and an intent's `limits`, to hold what the call counts
 *   ([limitTotal]); a payload without that is stored all the same. The one
 *   thing they do not give back in place is the whole text of a cut tool output, which [stepOutput] reads. A store
 *   persists payloads in its own versioned envelope and refuses a format it cannot read; no public Kait class is
 *   serialized, so changing one never changes stored data. Version your own payloads inside them.
 * - A finished run is never changed again, its approvals included.
 * - Approvals load in the order they were requested, and [saveRun] never changes them: `callAfterApproval` takes the
 *   last approval requested for a step as that step's approval and keeps none of its bookkeeping in the run's state.
 * - A change cancelled while the store is writing may or may not have been committed, and the caller cannot tell:
 *   load the run to find out. Repeating an identical [completeStep] or [failStep] is safe. A cancelled [startStep]
 *   that was committed shows as [StepRecord.Started] although no call was made; the store cannot tell that apart from
 *   a crash after the call, so reconcile it like any unknown outcome.
 *
 * A store may also implement [RunLeases], [RunRecords] and [RunStops], which the runtime finds with an `is` check. A store
 * that wraps another must therefore itself implement each of them that the wrapped store has, and forward it: delegation
 * with `ExecutionStore by inner` hides them, without an error (docs/stores.md, "Wrapping a store").
 *
 * kait-test's `ExecutionStoreContract` checks every operation, [failStep] included, and every
 * [ExecutionConflictReason]; the in-memory and JDBC stores run it, and a new store should too.
 */
@ExperimentalKaitApi
public interface ExecutionStore {
    /** Returns the run with all its steps and approvals as one consistent read, or null when [runId] was never saved. */
    public suspend fun loadRun(runId: String): StoredRun?

    /**
     * Returns at most [limit] runs that are not [RunStatus.Finished], ordered by run id, after [afterRunId] when given;
     * pass the last id of a page to get the next. A listed run may still be running in another process. Of a leased run
     * ([RunLeases]) the lease tells: it cannot be taken while its worker lives. Of any other, a run whose process stopped
     * and a run in progress look the same: before you reconcile its started steps, know that the owner is gone or that
     * [StepRecord.Started.startedAt] is older than your longest step.
     */
    public suspend fun listResumableRuns(limit: Int, afterRunId: String? = null): List<RunSnapshot>

    /**
     * Experimental: at most [limit] runs, finished ones included, ordered by run id, after [afterRunId] when given: pass
     * the last id of a page to get the next. Each filter given narrows the list: the runs with [status], and the runs
     * that started a write under [idempotencyKey], which is what the tool's `idempotencyKey` returned for it. An
     * application that has such a key, from the other system or from its own order number, finds the run with it, and
     * `toolWrites` of kait-core tells how the write ended.
     *
     * An empty list for a key does not say that the write was never made. Only a step of a stored run holds a key: a
     * write of a turn, or one called with `callAfterApproval`. A write of `invoke` or `stream` is in no step, a call
     * refused before it started used no key, a run that was deleted is not found, and one that 0.2.0-alpha.2 wrote is
     * found only once the JDBC store's `migrateSchema()` ran after it. Ask the other system by the key.
     *
     * Cost: the JDBC store finds a key of up to 512 characters in an index. For a longer one it reads every step it keeps,
     * some 15 ms for 100,000 steps in memory on a laptop and more from disk, so keep keys short. With [status] alone it
     * reads runs in the order of their ids until the page is full; [listResumableRuns] has an index for the runs that are
     * not finished. The in-memory store reads every step. A key with a NUL character throws IllegalArgumentException,
     * because no store keeps such a key where it can be found.
     *
     * The default throws KaitConfigurationException KAIT-E245 for a store that does not list its runs.
     */
    @ExperimentalKaitApi
    public suspend fun listRuns(
        limit: Int,
        afterRunId: String? = null,
        status: RunStatus? = null,
        idempotencyKey: String? = null,
    ): List<RunSnapshot> = throw KaitConfigurationException(
        "KAIT-E245",
        "This execution store does not list its runs by status or idempotency key, so no run was looked for. Use " +
            "InMemoryExecutionStore or JdbcExecutionStore, or implement listRuns in your store.",
    )

    /** Creates the run when [expectedVersion] is [RunSnapshot.NO_VERSION], otherwise replaces its status and state, and returns the new version. */
    public suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long

    /** Records [intent] for [step] before its external call and returns the new version; a step that already has a record conflicts. */
    public suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long

    /**
     * Records the confirmed [result] of [step], keeping its intent, and returns the new version; an identical result
     * already recorded returns the version that recorded it. `durableStep` calls it when its block returned. An
     * application reconciling a started step calls it too, which the step's owner may still be about to do: the
     * second writer gets KAIT-E126, so reconcile only a step whose owner is gone (see [listResumableRuns]).
     */
    public suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long

    /**
     * Records that [step] failed and returns the new version; an identical error already recorded returns the version
     * that recorded it. `durableStep` calls it when its block threw an exception that says nothing took effect, such
     * as [ToolException]; an application reconciling a started step calls it when the other system reports no effect.
     * Either way the record holds what the caller said, which Kait cannot check: a live owner can still
     * cause the effect after a reconciler recorded the failure (its own record then fails with KAIT-E126), so
     * reconcile only a step whose owner is gone (see [listResumableRuns]) and ask by the idempotency key before running
     * the work again.
     */
    public suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long

    /**
     * Experimental: the whole text the tool call of [step] returned, when the model was sent only a part of it (the
     * `maxToolOutputChars` of the agent) and the run has a store; null for a step that keeps no such text and for one this
     * store does not have. The runtime keeps the first 1,048,576 characters.
     *
     * The default reads it where the runtime wrote it, in the field `full` of the step's end. The in-memory and JDBC stores
     * keep it apart, so that [loadRun] does not bring it. A store that wraps such a store without delegating to it must
     * forward this function: the default then throws KaitConfigurationException KAIT-E251.
     */
    @ExperimentalKaitApi
    public suspend fun stepOutput(runId: String, step: StepKey): String? {
        val end = when (val record = loadRun(runId)?.stepRecord(step)) {
            null, is StepRecord.Started -> return null
            is StepRecord.Completed -> record.result
            is StepRecord.Failed -> record.error
        }
        if (end !is JsonObject || end["v"] != JsonPrimitive(1)) return null
        val full = end["full"] as? JsonObject ?: return null
        val text = full["text"] ?: throw KaitConfigurationException(
            "KAIT-E251",
            "Step '${step.id}' version ${step.version} of run '$runId' has a whole tool output that this execution " +
                "store does not read, so nothing was returned. Forward stepOutput to the store it wraps.",
        )
        return (text as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    /**
     * Experimental: the stored total [key], which the calls of tools with a limit (`limitTotal`) count toward, and 0 of both
     * for a key nothing counted.
     *
     * A store that has it keeps the total with the steps. An intent's field `limits` is a list of
     * `{"name", "key", "amount", "max"}`, no key twice, the amounts from 1 and [LimitTotal.used] plus [LimitTotal.held]
     * whole numbers to 2^53. [startStep] holds each amount in the change that records the start, and refuses the start with
     * [ExecutionConflictReason.LimitReached] when `used + held + amount` would pass `max`; a null `max`, which is legal only
     * beside an `approvalId`, holds the amount all the same, since a person let the call go over. [completeStep] of that
     * step moves the amounts from held to used and [failStep] drops them, each in its own change and once, however often
     * the same end is recorded. A run that is removed while a step of it has no end leaves what the step holds in `used`.
     *
     * The runtime asks it before a call of such a tool starts. The default throws KaitConfigurationException KAIT-E249 for a
     * store that does not count, so that the call does not run uncounted.
     */
    @ExperimentalKaitApi
    public suspend fun limitTotal(key: String): LimitTotal = throw KaitConfigurationException(
        "KAIT-E249",
        "This execution store does not count toward the limits of a tool, so nothing was counted and the tool did not run. " +
            "Use InMemoryExecutionStore or JdbcExecutionStore. In a store that wraps one of them, add override suspend fun " +
            "limitTotal(key: String) = inner.limitTotal(key), or compile it again when it delegates with 'by'; in a store " +
            "of your own, hold the amounts of an intent's limits in startStep as ExecutionStore.limitTotal says.",
    )

    /**
     * Experimental: adds [amount] to what is used of the stored total [key], in one change of its own, and returns the total
     * after it. No limit is checked here and nothing is held: it counts what was already spent, as the tokens of a model
     * call are once the call ended. An [amount] of 0 changes nothing and reads the total.
     *
     * The amount is a whole number from 0 to 2^53, and [LimitTotal.used] stops at 2^53. The key has 1 to 512 characters, is not
     * blank and has no NUL character. Anything else is an IllegalArgumentException. A change whose answer was lost may be in the
     * total or not, and the runtime does not add it again.
     *
     * The runtime asks it with 0 before each model call that a token limit over every run counts
     * (`budgetMiddleware(maxTokens, key)`), and with what the call used after it. The default throws KaitConfigurationException
     * KAIT-E249 for a store that does not count, so that the model is not asked uncounted.
     */
    @ExperimentalKaitApi
    public suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal = throw KaitConfigurationException(
        "KAIT-E249",
        "This execution store does not count toward a token limit over every run, so nothing was counted and the model was not " +
            "asked. Use InMemoryExecutionStore or JdbcExecutionStore. In a store that wraps one of them, add override suspend fun " +
            "addToLimitTotal(key: String, amount: Long) = inner.addToLimitTotal(key, amount), or compile it again when it " +
            "delegates with 'by'; in a store of your own, add the amount as ExecutionStore.addToLimitTotal says.",
    )

    /**
     * Records a pending approval [approvalId] on run [runId] for [binding] that expires at [expiresAt] and returns the
     * new run version; a [binding] for another run throws IllegalArgumentException.
     */
    public suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long

    /**
     * Approves or denies a pending, unexpired approval of a run that is not finished, once, and returns it; null when
     * the run has no such approval. An approval of a finished run conflicts with [ExecutionConflictReason.RunFinished].
     * Anyone may decide, the requester included, though `callAfterApproval` without a rule does not use an approval the
     * requester approved; the overload with an approver rule refuses deciders the application does not accept.
     */
    public suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord?

    /**
     * [decideApproval] that first asks the application's [approvers] rule whether [decidedBy] may decide the pending
     * approval: a decider the rule refuses gets [ExecutionConflictException] ([ExecutionConflictReason.ApproverRefused])
     * and the approval stays pending. The rule sees the pending record, its binding included, so it can refuse the
     * requesting principal or anyone outside the tenant. An approval that is not pending, or a run without it, is passed
     * to [decideApproval] unasked, which reports it as that call does. Without a rule anyone may decide; pass the same
     * rule to `callAfterApproval`, which checks it again before it uses the approval.
     */
    public suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? {
        val pending = loadApproval(runId, approvalId) ?: return null
        if (pending.state == ApprovalState.Pending && !approvers(pending, decidedBy)) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.ApproverRefused, approvalId = approvalId)
        }
        return decideApproval(runId, approvalId, approved, decidedBy)
    }

    /**
     * Approves pending, unexpired approval [approvalId] of a run that is not finished as [decidedBy] with [arguments] in
     * place of the requested call's, once, and returns it; null when the run has no such approval. The record keeps its
     * requested binding and records [arguments] as [ApprovalRecord.editedArguments], so it permits only
     * [ApprovalRecord.approvedBinding]. It refuses as [decideApproval] does, and records no change on a refusal. The
     * runtime checks the arguments against the tool's schema and the approver rule before it calls this. The default
     * throws KaitConfigurationException KAIT-E223 for a store that does not record changed arguments.
     */
    public suspend fun approveWithArguments(
        runId: String,
        approvalId: String,
        arguments: JsonObject,
        decidedBy: String,
    ): ApprovalRecord? = throw KaitConfigurationException(
        "KAIT-E223",
        "This execution store does not record an approval with changed arguments, so approval '$approvalId' of run " +
            "'$runId' was not decided. Use InMemoryExecutionStore or JdbcExecutionStore, or implement " +
            "approveWithArguments in your store.",
    )

    /**
     * Experimental: [decideApproval], or with [arguments] [approveWithArguments], that keeps [note] with the decision, in the
     * same change, as [ApprovalRecord.note]. It refuses as those do, and asks no approver rule: ask it first, or decide through
     * the agent, which does.
     *
     * The note is for people who read the approval later, such as a ticket number: no event, no model and no error text gets it.
     * One that is blank, longer than [ApprovalRecord.MAX_NOTE_LENGTH] characters or holds a control character, a line break
     * included, throws IllegalArgumentException. The default throws KaitConfigurationException KAIT-E253 for a store that keeps
     * no note, and decides nothing.
     */
    @ExperimentalKaitApi
    public suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject? = null,
    ): ApprovalRecord? = throw KaitConfigurationException(
        "KAIT-E253",
        "This execution store does not keep a note with a decision, so approval '$approvalId' of run '$runId' was not decided. " +
            "Decide it without a note, or use InMemoryExecutionStore or JdbcExecutionStore. In a store that wraps one of them, " +
            "forward decideApproval(runId, approvalId, approved, decidedBy, note, arguments) to it, or compile it again when it " +
            "delegates with 'by'; in a store of your own, write the note in the change that records the decision.",
    )

    /** Returns the approval [approvalId] of [runId], or null; a pending approval past its expiry reads as [ApprovalState.Expired]. */
    public suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord?

    /**
     * Experimental: the reference this store issued for approval [approvalId] of [runId] when it was requested, a
     * random token that names the approval and reveals nothing about it, its run or who requested it, as a task token
     * does; null for an approval the store does not have, and for every approval of a store that issues none, which
     * is the default. The application hands it to the person who should decide; [approvalByReference] resolves it.
     * The kaitTurns routes take it in a path, so a store that issues its own should use 16 to 256 base64url
     * characters, as the in-memory and JDBC stores do (32 random bytes).
     */
    @ExperimentalKaitApi
    public suspend fun approvalReference(runId: String, approvalId: String): String? = null

    /**
     * Experimental: the approval [reference] names, as [loadApproval] reads it; null for a reference this store did not
     * issue, or whose run it no longer keeps. The default returns null.
     */
    @ExperimentalKaitApi
    public suspend fun approvalByReference(reference: String): ApprovalRecord? = null

    /**
     * Experimental: at most [limit] approvals of runs that are not finished, in every state, ordered by expiry (to the
     * millisecond), run id and approval id, after [after] when given: pass the last record of a page to get the next.
     * Each filter given narrows the list: the approvals of run [runId], those whose binding names [tenant] or
     * [principal], and those that expire before [expiresBefore]. A pending approval past its expiry reads as
     * [ApprovalState.Expired] on the store's time, as [loadApproval] reads it. An application lists an owner's or a
     * tenant's approvals for a person to decide with it, and `finishExpiredTurns` finds the turns nobody continued.
     * The default implementation reads every run [listResumableRuns] lists, or the one run [runId] names; a store
     * with an index on expiry overrides it.
     */
    @ExperimentalKaitApi
    public suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord? = null,
        runId: String? = null,
        tenant: String? = null,
        principal: String? = null,
        expiresBefore: Instant? = null,
    ): List<ApprovalRecord> {
        require(limit > 0) { "limit must be positive; got $limit." }
        val now = now()
        val runs = if (runId != null) {
            listOfNotNull(loadRun(runId)?.takeIf { it.run.status != RunStatus.Finished })
        } else {
            buildList {
                var page: String? = null
                while (true) {
                    val listed = listResumableRuns(LISTING_PAGE, page)
                    if (listed.isEmpty()) break
                    listed.forEach { snapshot -> loadRun(snapshot.runId)?.takeIf { it.run.status != RunStatus.Finished }?.let(::add) }
                    page = listed.last().runId
                }
            }
        }
        return runs.asSequence()
            .flatMap { it.approvals.asSequence() }
            .filter { it.listedBy(tenant, principal, expiresBefore, after) }
            .map { if (it.state == ApprovalState.Pending && !now.isBefore(it.expiresAt)) it.withState(ApprovalState.Expired) else it }
            .sortedWith(approvalListingOrder)
            .take(limit)
            .toList()
    }

    /**
     * The store's time, from the clock it records [StepRecord.Started.startedAt] and checks approval expiry with.
     * `callAfterApproval` checks an approval's expiry at this time, both when it reads the approval and when the tool's
     * handler is about to run; no other clock is consulted. Every process over one storage must read the same time:
     * give each store instance the same clock, or let the JDBC store read PostgreSQL's time, which every process over
     * one server shares (on SQLite it is the clock of the host running the process).
     */
    public suspend fun now(): Instant
}

private const val LISTING_PAGE = 100

/** The order [ExecutionStore.listApprovals] lists approvals in: expiry to the millisecond, run id, approval id. */
@OptIn(ExperimentalKaitApi::class)
private val approvalListingOrder: Comparator<ApprovalRecord> =
    compareBy<ApprovalRecord>({ it.expiresAt.toEpochMilli() }, { it.binding.runId }, { it.approvalId })

/**
 * True when this approval passes [ExecutionStore.listApprovals]' filters [tenant], [principal] and [expiresBefore],
 * each when given, and comes after [after] in [approvalListingOrder].
 */
@OptIn(ExperimentalKaitApi::class)
private fun ApprovalRecord.listedBy(tenant: String?, principal: String?, expiresBefore: Instant?, after: ApprovalRecord?): Boolean =
    (tenant == null || binding.tenant == tenant) &&
        (principal == null || binding.principal == principal) &&
        (expiresBefore == null || expiresAt.toEpochMilli() < expiresBefore.toEpochMilli()) &&
        (after == null || approvalListingOrder.compare(this, after) > 0)

/** Lifecycle of a durable run; only [Finished] runs are left out of [ExecutionStore.listResumableRuns]. */
@ExperimentalKaitApi
public enum class RunStatus {
    /** Running, or the process running it stopped. */
    Running,

    /** Waiting for an approval or another outside event. */
    Waiting,

    /** Done for good; the run is never changed again. */
    Finished,
}

/** The stored snapshot of a run: its [status], the caller's opaque [state] and the [version] it was stored at. A plain class: changed copies come from the `with` functions. */
@ExperimentalKaitApi
public class RunSnapshot(
    /** Run identity, stable across processes. */
    public val runId: String,
    /** Lifecycle status. */
    public val status: RunStatus,
    /** Caller-defined JSON that neither the store nor Kait interprets; Kait keeps its own records beside it. */
    public val state: JsonElement,
    /** Version of the run; every change returns a greater one. */
    public val version: Long,
) {
    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): RunSnapshot = RunSnapshot(runId, status, state, version)

    /** Returns a copy with [status] replaced. */
    public fun withStatus(status: RunStatus): RunSnapshot = RunSnapshot(runId, status, state, version)

    /** Returns a copy with [state] replaced. */
    public fun withState(state: JsonElement): RunSnapshot = RunSnapshot(runId, status, state, version)

    /** Returns a copy with [version] replaced. */
    public fun withVersion(version: Long): RunSnapshot = RunSnapshot(runId, status, state, version)

    override fun equals(other: Any?): Boolean =
        other is RunSnapshot &&
            runId == other.runId &&
            status == other.status &&
            state == other.state &&
            version == other.version

    override fun hashCode(): Int = listOf(runId, status, state, version).hashCode()

    override fun toString(): String = "RunSnapshot(runId=$runId, status=$status, state=$state, version=$version)"

    /** Holds the version of a run that was never saved. */
    public companion object {
        /** Version 0 of a run that was never saved; pass it to [ExecutionStore.saveRun] to create the run. */
        public const val NO_VERSION: Long = 0L
    }
}

/** Identity of a durable step in a run: [id] plus the [version] of the step's code; a new version is a new step. A blank [id] or a negative [version] throws IllegalArgumentException. */
@ExperimentalKaitApi
public data class StepKey(
    /** Step id, unique within the run. */
    public val id: String,
    /** Version of the step's code; zero or greater. */
    public val version: Int,
) {
    init {
        require(id.isNotBlank()) { "StepKey id must not be blank; pass a stable name such as \"book-hotel\"." }
        require(version >= 0) { "StepKey version must be 0 or greater; got $version." }
    }
}

/** What the store knows about one step; the subclass is the state, so an unknown outcome cannot be mistaken for a result. Each kind is a plain class: changed copies come from the `with` functions. */
@ExperimentalKaitApi
public sealed class StepRecord {
    /** The step this record is about. */
    public abstract val step: StepKey

    /** Intent recorded before the call, or null for a step completed or failed without a recorded start. */
    public abstract val intent: JsonElement?

    /** Run version at which this state was recorded. */
    public abstract val runVersion: Long

    /**
     * Intent recorded, outcome not: on resume the call may or may not have happened, and the step is never started
     * again. The process that started it may still be running it; see [StoredRun.outcomeUnknown] before you reconcile.
     */
    public class Started private constructor(
        /** The step that was started. */
        override val step: StepKey,
        /** Intent recorded before the call; never null for a started step. */
        override val intent: JsonElement,
        /** Run version at which the start was recorded. */
        override val runVersion: Long,
        /**
         * When the store recorded the start, read from the store's clock, so an operator can tell how long a step has
         * been Started; null from a store that does not record it. Read-only: Kait never decides anything by it.
         */
        public val startedAt: Instant?,
    ) : StepRecord() {
        /** Record with no [startedAt]; a store that records it sets it with [withStartedAt]. */
        public constructor(step: StepKey, intent: JsonElement, runVersion: Long) : this(step, intent, runVersion, null)

        /** Returns a copy with [step] replaced. */
        public fun withStep(step: StepKey): Started = Started(step, intent, runVersion, startedAt)

        /** Returns a copy with [intent] replaced. */
        public fun withIntent(intent: JsonElement): Started = Started(step, intent, runVersion, startedAt)

        /** Returns a copy with [runVersion] replaced. */
        public fun withRunVersion(runVersion: Long): Started = Started(step, intent, runVersion, startedAt)

        /** Returns a copy with [startedAt] replaced. */
        public fun withStartedAt(startedAt: Instant?): Started = Started(step, intent, runVersion, startedAt)

        override fun equals(other: Any?): Boolean =
            other is Started &&
                step == other.step &&
                intent == other.intent &&
                runVersion == other.runVersion &&
                startedAt == other.startedAt

        override fun hashCode(): Int = listOf(step, intent, runVersion, startedAt).hashCode()

        override fun toString(): String =
            "Started(step=$step, intent=$intent, runVersion=$runVersion, startedAt=$startedAt)"
    }

    /** Confirmed result; resume returns it instead of calling again. */
    public class Completed(
        /** The step that completed. */
        override val step: StepKey,
        /** Intent recorded before the call, or null when the step completed without a recorded start. */
        override val intent: JsonElement?,
        /** Caller-defined result JSON. */
        public val result: JsonElement,
        /** Run version at which the result was recorded. */
        override val runVersion: Long,
    ) : StepRecord() {
        /** Returns a copy with [step] replaced. */
        public fun withStep(step: StepKey): Completed = Completed(step, intent, result, runVersion)

        /** Returns a copy with [intent] replaced. */
        public fun withIntent(intent: JsonElement?): Completed = Completed(step, intent, result, runVersion)

        /** Returns a copy with [result] replaced. */
        public fun withResult(result: JsonElement): Completed = Completed(step, intent, result, runVersion)

        /** Returns a copy with [runVersion] replaced. */
        public fun withRunVersion(runVersion: Long): Completed = Completed(step, intent, result, runVersion)

        override fun equals(other: Any?): Boolean =
            other is Completed &&
                step == other.step &&
                intent == other.intent &&
                result == other.result &&
                runVersion == other.runVersion

        override fun hashCode(): Int = listOf(step, intent, result, runVersion).hashCode()

        override fun toString(): String =
            "Completed(step=$step, intent=$intent, result=$result, runVersion=$runVersion)"
    }

    /**
     * Recorded failure; final for this step key. Written by `durableStep` when its block threw an exception that says
     * nothing took effect, such as [ToolException]; by `callAfterApproval` when the approver denied the call, which
     * never ran, or its tool said nothing took effect; or by the application with [ExecutionStore.failStep], which a
     * live owner of the step may have outrun. Kait takes that word and cannot check it: ask the other system by the
     * idempotency key before running the work again. A block that failed any other way leaves the step [Started].
     */
    public class Failed(
        /** The step that failed. */
        override val step: StepKey,
        /** Intent recorded before the call, or null when the step failed without a recorded start. */
        override val intent: JsonElement?,
        /** Caller-defined error JSON. */
        public val error: JsonElement,
        /** Run version at which the failure was recorded. */
        override val runVersion: Long,
    ) : StepRecord() {
        /** Returns a copy with [step] replaced. */
        public fun withStep(step: StepKey): Failed = Failed(step, intent, error, runVersion)

        /** Returns a copy with [intent] replaced. */
        public fun withIntent(intent: JsonElement?): Failed = Failed(step, intent, error, runVersion)

        /** Returns a copy with [error] replaced. */
        public fun withError(error: JsonElement): Failed = Failed(step, intent, error, runVersion)

        /** Returns a copy with [runVersion] replaced. */
        public fun withRunVersion(runVersion: Long): Failed = Failed(step, intent, error, runVersion)

        override fun equals(other: Any?): Boolean =
            other is Failed &&
                step == other.step &&
                intent == other.intent &&
                error == other.error &&
                runVersion == other.runVersion

        override fun hashCode(): Int = listOf(step, intent, error, runVersion).hashCode()

        override fun toString(): String = "Failed(step=$step, intent=$intent, error=$error, runVersion=$runVersion)"
    }
}

/** A run with its steps, ordered by the version that recorded them, and its approvals, in the order they were requested. A plain class: changed copies come from the `with` functions. */
@ExperimentalKaitApi
public class StoredRun(
    /** The run snapshot. */
    public val run: RunSnapshot,
    /** Step records, oldest change first. */
    public val steps: List<StepRecord>,
    /** Approvals of the run, oldest request first. */
    public val approvals: List<ApprovalRecord>,
) {
    /** Returns a copy with [run] replaced. */
    public fun withRun(run: RunSnapshot): StoredRun = StoredRun(run, steps, approvals)

    /** Returns a copy with [steps] replaced. */
    public fun withSteps(steps: List<StepRecord>): StoredRun = StoredRun(run, steps, approvals)

    /** Returns a copy with [approvals] replaced. */
    public fun withApprovals(approvals: List<ApprovalRecord>): StoredRun = StoredRun(run, steps, approvals)

    override fun equals(other: Any?): Boolean =
        other is StoredRun &&
            run == other.run &&
            steps == other.steps &&
            approvals == other.approvals

    override fun hashCode(): Int = listOf(run, steps, approvals).hashCode()

    override fun toString(): String = "StoredRun(run=$run, steps=$steps, approvals=$approvals)"

    /**
     * Steps whose intent is recorded but whose outcome is not: never call them again without reconciling. Such a step
     * may still be running in the process that started it; reconcile it only when you know that process is gone, or
     * when its [StepRecord.Started.startedAt] is older than a bound you choose that exceeds your longest step.
     */
    public val outcomeUnknown: List<StepRecord.Started>
        get() = steps.filterIsInstance<StepRecord.Started>()

    /** The record of [step], or null when the step has none. */
    public fun stepRecord(step: StepKey): StepRecord? = steps.firstOrNull { it.step == step }

    /** The approval [approvalId], or null. */
    public fun approvalRecord(approvalId: String): ApprovalRecord? = approvals.firstOrNull { it.approvalId == approvalId }
}

/** Exactly what an approval allows: one tool call with these arguments, in this run and step, for this principal, tenant and domain version. A plain class: changed copies come from the `with` functions. */
@ExperimentalKaitApi
public class ApprovalBinding(
    /** Run the approval belongs to. */
    public val runId: String,
    /** Step that makes the call. */
    public val step: StepKey,
    /** Tool to call. */
    public val toolName: String,
    /** [canonicalArgumentsHash] of the tool arguments. */
    public val argumentsHash: String,
    /** Principal the run acts for. */
    public val principal: String,
    /** Tenant the run acts in; pass one fixed value in a single-tenant application. */
    public val tenant: String,
    /** Version of the business object the approval is about, such as a quote; another version needs a new approval. */
    public val domainVersion: String,
) {
    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [step] replaced. */
    public fun withStep(step: StepKey): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [toolName] replaced. */
    public fun withToolName(toolName: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [argumentsHash] replaced. */
    public fun withArgumentsHash(argumentsHash: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [principal] replaced. */
    public fun withPrincipal(principal: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [tenant] replaced. */
    public fun withTenant(tenant: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    /** Returns a copy with [domainVersion] replaced. */
    public fun withDomainVersion(domainVersion: String): ApprovalBinding =
        ApprovalBinding(runId, step, toolName, argumentsHash, principal, tenant, domainVersion)

    override fun equals(other: Any?): Boolean =
        other is ApprovalBinding &&
            runId == other.runId &&
            step == other.step &&
            toolName == other.toolName &&
            argumentsHash == other.argumentsHash &&
            principal == other.principal &&
            tenant == other.tenant &&
            domainVersion == other.domainVersion

    override fun hashCode(): Int =
        listOf(runId, step, toolName, argumentsHash, principal, tenant, domainVersion).hashCode()

    override fun toString(): String =
        "ApprovalBinding(runId=$runId, step=$step, toolName=$toolName, argumentsHash=$argumentsHash, " +
            "principal=$principal, tenant=$tenant, domainVersion=$domainVersion)"
}

/** Decision state of an approval. */
@ExperimentalKaitApi
public enum class ApprovalState {
    /** Waiting for a decision. */
    Pending,

    /** Approved before expiry. */
    Approved,

    /** Denied. */
    Denied,

    /** Not decided before expiry; it can no longer be decided. */
    Expired,
}

/**
 * A stored approval: its [binding], [expiresAt], decision [state], who decided and when, the arguments the approver approved
 * in place of the requested ones, if any, and the approver's [note]. A plain class: changed copies come from the `with`
 * functions.
 */
@ExperimentalKaitApi
public class ApprovalRecord private constructor(
    /** Approval id, unique within the run. */
    public val approvalId: String,
    /** The call the approval was requested for, kept as requested when an approver changed its arguments. */
    public val binding: ApprovalBinding,
    /** Instant from which the approval can neither be decided nor used. */
    public val expiresAt: Instant,
    /** Decision state; a pending approval past [expiresAt] reads as [ApprovalState.Expired]. */
    public val state: ApprovalState,
    /** Who approved or denied it; null otherwise. */
    public val decidedBy: String?,
    /** When it was approved or denied; null otherwise. */
    public val decidedAt: Instant?,
    /**
     * The arguments the approver approved in place of the requested call's, recorded with the decision; null when the
     * call was approved, or denied, as requested. The approval then permits only [approvedBinding].
     */
    public val editedArguments: JsonObject?,
    /**
     * Experimental: what the one who decided wrote down for later readers, such as a ticket number; null when they wrote
     * nothing. It is in no event and no model reads it.
     */
    public val note: String?,
) {
    /**
     * A record without changed arguments or a note; a store that records them sets them with [withEditedArguments] and
     * [withNote].
     */
    public constructor(
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        state: ApprovalState,
        decidedBy: String?,
        decidedAt: Instant?,
    ) : this(approvalId, binding, expiresAt, state, decidedBy, decidedAt, null, null)

    /** The call the approval permits: [binding], with the hash of [editedArguments] when the approver changed them. */
    public val approvedBinding: ApprovalBinding
        get() = editedArguments?.let { binding.withArgumentsHash(canonicalArgumentsHash(it)) } ?: binding

    /** Returns a copy with [approvalId] replaced. */
    public fun withApprovalId(approvalId: String): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [binding] replaced. */
    public fun withBinding(binding: ApprovalBinding): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [expiresAt] replaced. */
    public fun withExpiresAt(expiresAt: Instant): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [state] replaced. */
    public fun withState(state: ApprovalState): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [decidedBy] replaced. */
    public fun withDecidedBy(decidedBy: String?): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [decidedAt] replaced. */
    public fun withDecidedAt(decidedAt: Instant?): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Returns a copy with [editedArguments] replaced. */
    public fun withEditedArguments(editedArguments: JsonObject?): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    /** Experimental: returns a copy with [note] replaced. */
    @ExperimentalKaitApi
    public fun withNote(note: String?): ApprovalRecord =
        ApprovalRecord(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note)

    override fun equals(other: Any?): Boolean =
        other is ApprovalRecord &&
            approvalId == other.approvalId &&
            binding == other.binding &&
            expiresAt == other.expiresAt &&
            state == other.state &&
            decidedBy == other.decidedBy &&
            decidedAt == other.decidedAt &&
            editedArguments == other.editedArguments &&
            note == other.note

    override fun hashCode(): Int = listOf(approvalId, binding, expiresAt, state, decidedBy, decidedAt, editedArguments, note).hashCode()

    override fun toString(): String =
        "ApprovalRecord(approvalId=$approvalId, binding=$binding, expiresAt=$expiresAt, state=$state, " +
            "decidedBy=$decidedBy, decidedAt=$decidedAt, editedArguments=$editedArguments, note=$note)"

    /**
     * True only when approved, bound to exactly [binding], which is [approvedBinding], and [now] is before [expiresAt];
     * anything else needs a new approval. With changed arguments the requested call is not permitted.
     */
    public fun permits(binding: ApprovalBinding, now: Instant): Boolean =
        state == ApprovalState.Approved && approvedBinding == binding && now.isBefore(expiresAt)

    /** Holds the bound of a [note]. */
    public companion object {
        /** Experimental: the longest [note] a decision takes, in characters. */
        @ExperimentalKaitApi
        public const val MAX_NOTE_LENGTH: Int = 1000
    }
}

/** Why an [ExecutionStore] change was refused. */
@ExperimentalKaitApi
public enum class ExecutionConflictReason {
    /**
     * The expected version is not the stored version of the run; 0 when the run was never saved. Without an expected
     * version: the change came from no live lease of a run a [RunLeases] store leases, or a lease of a run created
     * outside any lease was asked for. A database that aborted every try of a change because of other transactions gives
     * this reason too; when the run did not move, the message says so and the same change can be made again.
     */
    StaleVersion,

    /** The run is finished and is never changed again. */
    RunFinished,

    /**
     * The step has a recorded intent and no outcome, so its call may have happened, or may still be in flight at the
     * other system. The `start`, `resume` or run scope that made the call gets this at once
     * ([ExecutionConflictException.startedHere]); any other gets it once the lease the step recorded ended
     * ([ExecutionConflictException.leaseUntil]), or at once for a step that recorded none.
     */
    StepOutcomeUnknown,

    /** The step already completed: with a different result, or it cannot be started or failed. */
    StepCompleted,

    /** The step already failed: with a different error, or it cannot be started or completed. */
    StepFailed,

    /** The run already has an approval with this id. */
    ApprovalExists,

    /** The approval was already approved or denied. */
    ApprovalDecided,

    /** The approval expired before this decision, or before the resumed run could use it. */
    ApprovalExpired,

    /** The application's approver rule does not accept this decider for this approval, which stays pending. */
    ApproverRefused,

    /**
     * The step was recorded for a call approved under another binding (principal, tenant, domain version or arguments),
     * so its record is not handed to this call and the tool did not run. The runtime's exception has a suppressed one
     * that names the parts that differ, without their values.
     */
    ApprovalBindingMismatch,

    /**
     * The step was started by a process whose lease on it has not ended, so its call may still be running there; it is
     * not started again, and its outcome is not reported unknown and not recorded as failed before the lease ends. That it
     * took effect may be recorded meanwhile. Without a step: another worker
     * holds a live lease of the run ([RunLeases]), or, with an approval, holds the delegated work that asked for it.
     */
    StepRunning,

    /**
     * The execution store has no such run for this owner: none under this id, or one another owner started. The two
     * are told apart by nothing, so a caller learns nothing about a run that is not theirs. With a step: the run that held
     * the turn of that [KaitRunScope.turnStep] is gone.
     */
    RunNotFound,

    /**
     * The step was not started, because what its call counts would take a stored total ([ExecutionStore.limitTotal]) over
     * its limit. Nothing was held or recorded, and the call did not run. In a turn the model reads the limit's text and the
     * turn goes on.
     */
    LimitReached,

    /**
     * Someone asked for the run to stop ([RunStops.requestStop]), so no step of it starts: nothing was recorded and the call did
     * not run. A turn stops for it and returns [Turn.Stopped]. A run scope throws this from its next step, and what the
     * application does then is its own; work that undoes earlier steps runs under a run id of its own.
     */
    StopRequested,
}

/**
 * An [ExecutionStore] change was refused for [reason] and nothing was written (KAIT-E126); reload the run before
 * deciding again. Unlike other Kait exceptions its [outcome] depends on [reason]: `UnknownOutcome` for
 * [ExecutionConflictReason.StepOutcomeUnknown], `Rejected` for [ExecutionConflictReason.ApprovalDecided],
 * [ExecutionConflictReason.ApprovalExpired], [ExecutionConflictReason.ApproverRefused],
 * [ExecutionConflictReason.ApprovalBindingMismatch], [ExecutionConflictReason.RunNotFound],
 * [ExecutionConflictReason.LimitReached] and [ExecutionConflictReason.StopRequested], and `CheckpointFailure` for every other
 * reason.
 *
 * The longer constructors also take what is known of the start of [step]: [startedHere], [leaseUntil] and [unknown].
 */
@ExperimentalKaitApi
public class ExecutionConflictException(
    /** Run whose change was refused. */
    public val runId: String,
    /** Why it was refused. */
    public val reason: ExecutionConflictReason,
    /** Version the change expected; null for approval decisions, which do not use the run version, and for run lease refusals. */
    public val expectedVersion: Long?,
    /** Version found in the store; null when not read. */
    public val actualVersion: Long?,
    /** Step involved, if any. */
    public val step: StepKey?,
    /** Approval involved, if any. */
    public val approvalId: String?,
    /**
     * True when the `start`, `resume` or run scope that throws this started [step] itself, a child agent's run
     * included: its call may still be in flight, so a "not found" from the other system is not yet an answer. False
     * when another one started it or Kait cannot tell, which does not say that the call is over.
     */
    public val startedHere: Boolean,
    /**
     * End of the lease that stands in the way, on the store's time ([ExecutionStore.now]); null when it was not read or
     * there is none. With a [step] it is the lease the start of that step recorded: the process that started the step
     * calls the tool only before it, which bounds that process, not the other system, which may still be working on what
     * was sent. Without one it is the run's own lease ([RunLeases]), which its worker keeps renewing while it lives: the
     * run is free then only if that worker is gone.
     */
    public val leaseUntil: Instant?,
    /**
     * For a [step] that was started and has no recorded end: why it is not known whether it took effect, since when, and the
     * key to ask the other system by, as `recordedWrite` returns it for a write of its own. Null for any other refusal, and
     * for one that a store or the call at work on the step made itself.
     */
    public val unknown: WriteOutcome.Unknown?,
) : KaitException(
    conflictMessage(runId, reason, expectedVersion, actualVersion, step, approvalId, startedHere, leaseUntil),
    outcome = when (reason) {
        ExecutionConflictReason.StepOutcomeUnknown -> RunOutcome.UnknownOutcome
        ExecutionConflictReason.ApprovalDecided, ExecutionConflictReason.ApprovalExpired,
        ExecutionConflictReason.ApproverRefused, ExecutionConflictReason.ApprovalBindingMismatch,
        ExecutionConflictReason.RunNotFound, ExecutionConflictReason.LimitReached, ExecutionConflictReason.StopRequested,
        -> RunOutcome.Rejected
        else -> RunOutcome.CheckpointFailure
    },
    code = "KAIT-E126",
) {
    /** A conflict whose [unknown] is null. */
    public constructor(
        runId: String,
        reason: ExecutionConflictReason,
        expectedVersion: Long?,
        actualVersion: Long?,
        step: StepKey?,
        approvalId: String?,
        startedHere: Boolean,
        leaseUntil: Instant?,
    ) : this(runId, reason, expectedVersion, actualVersion, step, approvalId, startedHere, leaseUntil, unknown = null)

    /** A conflict that says nothing of how its step was started: [startedHere] is false, [leaseUntil] and [unknown] are null. */
    public constructor(
        runId: String,
        reason: ExecutionConflictReason,
        expectedVersion: Long? = null,
        actualVersion: Long? = null,
        step: StepKey? = null,
        approvalId: String? = null,
    ) : this(runId, reason, expectedVersion, actualVersion, step, approvalId, startedHere = false, leaseUntil = null, unknown = null)
}

/**
 * An execution store failed in a call for run [runId], because it lost its connection, could not open one or its
 * database failed, so a change the call made may or may not have been stored (KAIT-E143). A store throws it with its
 * driver's failure as the cause. The turn it reaches is not finished: it keeps its state, so resume it once the store
 * answers.
 *
 * The runtime makes a call that changes nothing when it is repeated again, three tries in all with the waits of a
 * tool's retry: [ExecutionStore.completeStep], [ExecutionStore.failStep] and [RunRecords.appendRunEvent]. When none gets
 * through for the outcome of [step], what the step did is recorded nowhere unless [ExecutionStore.loadRun] shows it, so
 * ask the other system and reconcile the step. Any other call, [ExecutionStore.saveRun] and [ExecutionStore.startStep]
 * included, it makes once, and so should you: load the run, or read its record with [RunRecords.runRecord], and decide
 * from what it holds. A step whose start failed this way was not run by the call that got this, and when the load shows
 * it started it is reconciled, never started again. A store that throws anything else for its own failure gets one try,
 * and its turn keeps its state too.
 */
@ExperimentalKaitApi
public class StoreConnectionException(
    /** Run the call was for. */
    public val runId: String,
    /** Step whose outcome was being recorded; null for any other call. */
    public val step: StepKey?,
    message: String,
    cause: Throwable,
) : KaitException(
    message,
    cause,
    outcome = if (step != null) RunOutcome.UnknownOutcome else RunOutcome.CheckpointFailure,
    code = "KAIT-E143",
)

@OptIn(ExperimentalKaitApi::class)
private fun conflictMessage(
    runId: String,
    reason: ExecutionConflictReason,
    expectedVersion: Long?,
    actualVersion: Long?,
    step: StepKey?,
    approvalId: String?,
    startedHere: Boolean,
    leaseUntil: Instant?,
): String {
    val stepName = step?.let { "Step '${it.id}' version ${it.version} of run '$runId'" } ?: "A step of run '$runId'"
    return when (reason) {
        ExecutionConflictReason.StaleVersion -> if (expectedVersion == null && actualVersion == null) {
            "Run '$runId' was not changed: this coroutine holds no live lease of it from this store. The lease ended, " +
                "was lost or taken over by another worker, the code runs outside withRunLease, or the run was created " +
                "outside any lease and cannot be leased. Continue the run in a new withRunLease call, which reads what " +
                "the store holds; a step a lost lease started stays started until it is reconciled."
        } else if (actualVersion != null && (expectedVersion == null || expectedVersion == actualVersion)) {
            "The change of run '$runId' was not applied: the database aborted every try of it, because other transactions " +
                "kept changing a row it needs, such as the total of a limit that many runs count toward, or kept the " +
                "database locked. The run is at version $actualVersion (0 when it was never saved)" +
                (if (expectedVersion == null) "" else ", the version this change expected, so nobody else changed it") +
                ". Nothing was written. Make the same change again."
        } else {
            "Run '$runId' is at version $actualVersion (0 when it was never saved), not the expected version " +
                "$expectedVersion: another writer changed it first and this change was not applied. Load the run and " +
                "decide again from what it holds; never repeat a step whose outcome you cannot see."
        }
        ExecutionConflictReason.RunFinished -> if (step == null) {
            "Run '$runId' is finished and is never changed again; this change was not applied. Use a new run id for new work."
        } else {
            "$stepName was still started when the run was finished, and a finished run takes no record of what it did; " +
                "nothing was recorded. Its call may already have happened: check with the system it called by your " +
                "idempotency key, keep the answer in your own records, and do not repeat the work before you have it."
        }
        ExecutionConflictReason.StepOutcomeUnknown ->
            "$stepName has a recorded intent but no outcome, so its call may already have happened; it is not started " +
                "again. " +
                when {
                    startedHere ->
                        "It was started here, by this start, resume or run scope, and got no answer to record, so the " +
                            "call may still be in flight and the other system still working on it. "
                    leaseUntil != null ->
                        "It was started by another start, resume or run scope, which runs the call only until its lease " +
                            "ends, at $leaseUntil on the store's time. "
                    else ->
                        "Kait cannot tell here who started it, or whether they still run it. "
                } +
                "Do not retry it under a new step id or version, which would repeat the call, unless the step " +
                "has no outside effect. Ask the system it called by the idempotency key the call sent, then record " +
                "what you confirmed with completeStep or failStep; for a step Kait started, reconcileCompleted and " +
                "reconcileFailed in kait-core record it as Kait reads it. Treat \"not found\" as not yet known until " +
                "the call can no longer land: its own timeout, or the time that system keeps the key, has passed. " +
                "Never record a failure on a first \"not found\". A step with no outside effect is recorded as " +
                "failed before its version is raised."
        ExecutionConflictReason.StepCompleted ->
            "$stepName already completed with a recorded result; this change was not applied. Use the stored result " +
                "from loadRun, or use a new step id or version for new work. If you were settling it with another answer, " +
                "the recorded one stands: ask the other system which is right."
        ExecutionConflictReason.StepFailed ->
            "$stepName already failed with a recorded error, which is final; this change was not applied. The step " +
                "said nothing took effect or someone recorded a failure, and Kait does not know whether its effect " +
                "happened: check the other system by your idempotency key before running the work again."
        ExecutionConflictReason.ApprovalExists ->
            "Run '$runId' already has approval '$approvalId'; this request was not applied. Use a new approval id."
        ExecutionConflictReason.ApprovalDecided ->
            "Approval '$approvalId' of run '$runId' was already decided; this decision was not applied. Load the " +
                "approval to see the decision."
        ExecutionConflictReason.ApprovalExpired ->
            "Approval '$approvalId' of run '$runId' expired before it could be decided or used; nothing was applied. " +
                "Request a new approval on current data, with a new expiresAt."
        ExecutionConflictReason.ApproverRefused ->
            "Approval '$approvalId' of run '$runId' may not be decided by this decider: the application's approver " +
                "rule refused them, and the approval stays pending. Ask an approver the rule accepts to decide it."
        ExecutionConflictReason.ApprovalBindingMismatch ->
            "$stepName belongs to another call than this one" +
                (approvalId?.let { ", approved or paused for approval under approval '$it'" } ?: "") +
                ": the tool, the arguments, the principal, the tenant or the domain version differs, and a suppressed " +
                "exception of the runtime names which. No record was returned, nothing was recorded and the tool did not " +
                "run. In a turn, principal and tenant come from the context: resume with the context of the user who " +
                "started the turn, not of the approver; when the domain version moved, start a new turn on current " +
                "data. For callAfterApproval, pass the values the approval was requested with, or use a new step id, " +
                "version or run id for another call."
        ExecutionConflictReason.StepRunning -> if (step == null && approvalId != null) {
            "Another worker holds the delegated work that asked for approval '$approvalId' of run '$runId', or took it " +
                "over while this decision was recorded, so the decision may be recorded without its result. Pass the " +
                "same decision again later: one recorded before counts as applied, and a worker's lease ends at most " +
                "30 seconds after it stops renewing it."
        } else if (step == null) {
            "Run '$runId' is held by another worker whose run lease has not ended; nothing was run or written. Try again " +
                (leaseUntil?.let { "after $it on the store's clock, when the lease ends unless its worker renews it: " } ?: "later: ") +
                "a lease ends at most 30 seconds after its worker stops renewing it."
        } else {
            "$stepName was started by a call still running in this process, or by another process whose lease on " +
                "it has not ended, so its call may still be running; it was not started again and nothing was written. " +
                (leaseUntil?.let { "That lease ends at $it on the store's time. " } ?: "") +
                "Resume the run after that call ended or the lease in the step's intent (leaseUntil) has passed: by " +
                "then the step is recorded, or its outcome is unknown. If the other system confirms that the call took " +
                "effect, reconcileCompleted is accepted now; reconcileFailed has to wait until that call or lease ended, " +
                "because the call can still arrive."
        }
        ExecutionConflictReason.RunNotFound -> if (step != null) {
            "Run '$runId', which holds the turn of step '${step.id}' version ${step.version}, is gone from the execution " +
                "store with every write it recorded, so nothing ran and no second turn was started. Find out from the " +
                "systems its tools write to what was done, then record the step in the run that has it with " +
                "reconcileCompleted or reconcileFailed."
        } else {
            "No run '$runId' for this owner in the execution store, so nothing was resumed or recorded. Resume with " +
                "the run id start returned and the owner it was started for, taken from the authenticated session, " +
                "through an agent built with the same execution store."
        }
        ExecutionConflictReason.LimitReached ->
            "$stepName was not started, because it would take a stored total over its limit, so nothing was held or " +
                "recorded and nothing ran. The limit of a call is the one its tool declares: read the total with " +
                "limitTotal, which goes down when a started step that holds some of it is recorded as failed, and use a " +
                "new key for a new period. One run holds at most 64 turn steps: put the others in a run of their own."
        ExecutionConflictReason.StopRequested ->
            "$stepName was not started, because someone asked for the run to stop, so nothing was recorded and the call did " +
                "not run. runStop in kait-core says who asked, why and what the run did. After a resumable request, open or " +
                "resume the run again to go on; after one that finishes the run, do new work under a new run id, also work " +
                "that undoes earlier steps."
    }
}

/**
 * Hash of tool [arguments] for [ApprovalBinding.argumentsHash]: SHA-256 of the JSON with object keys sorted and no
 * whitespace, as `sha256:<hex>`. Numbers are kept as written, so 12.5 and 12.50 differ and need a new approval.
 */
@ExperimentalKaitApi
public fun canonicalArgumentsHash(arguments: JsonObject): String {
    val canonical = StringBuilder().also { appendCanonical(arguments, it) }.toString()
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    return "sha256:" + digest.joinToString("") { "%02x".format(it) }
}

private fun appendCanonical(element: JsonElement, out: StringBuilder) {
    when (element) {
        is JsonObject -> {
            out.append('{')
            element.entries.sortedBy { it.key }.forEachIndexed { index, (key, value) ->
                if (index > 0) out.append(',')
                out.append(JsonPrimitive(key).toString()).append(':')
                appendCanonical(value, out)
            }
            out.append('}')
        }
        is JsonArray -> {
            out.append('[')
            element.forEachIndexed { index, value ->
                if (index > 0) out.append(',')
                appendCanonical(value, out)
            }
            out.append(']')
        }
        is JsonPrimitive -> out.append(element.toString())
    }
}
