package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Bounded, thread-safe in-memory [ExecutionStore] for tests and single-process use; everything is lost on process exit.
 * Only finished runs are evicted, least recently used first: a full store of unfinished runs, or a run at its step or
 * approval bound, refuses the new record with [IllegalStateException] instead of forgetting an unknown outcome.
 * Versions come from one counter of the whole store, so a run created again under the id of an evicted one never gets
 * a version the evicted run had, and a writer still holding one gets a conflict.
 * It has no `clear`, unlike [InMemoryCheckpointer]: create a new store to start empty.
 *
 * Its run leases ([RunLeases]) hold within this store object, so within one process; they read the store's clock. A
 * leased run that is finished and evicted keeps its id, so that id is never leased or created again.
 *
 * It keeps each run's record ([RunRecords]) with the run, under the same lock, and drops it when the run is evicted. At
 * 100,000 events a record is full: a change that would record one more is refused with [IllegalStateException], except
 * the end of a started step and the finish, and a lease is taken or given up without its event.
 *
 * It takes requests to stop a run ([RunStops]) and keeps each with its run, until the run is evicted.
 *
 * It counts toward the limits of tools ([limitTotal]) for as long as the store lives: a total stays when the runs that
 * counted toward it are evicted, one small entry for each key, and what an evicted run's step without an end held stays
 * in it as used.
 */
@ExperimentalKaitApi
public class InMemoryExecutionStore(
    /** Maximum runs kept; default 1000. */
    public val maxRuns: Int = 1_000,
    /** Maximum step records per run; default 1000. */
    public val maxStepsPerRun: Int = 1_000,
    /** Maximum approvals per run; default 100. */
    public val maxApprovalsPerRun: Int = 100,
    /** Clock that approval expiry, decision times and [StepRecord.Started.startedAt] are read from; default the system UTC clock. Private, unlike the bounds: it is a test seam, not configuration to read back. */
    private val clock: Clock = Clock.systemUTC(),
) : RunLeases, RunRecords, RunStops, FileStoreProvider {
    private var files: InMemoryFileStore = InMemoryFileStore(clock = clock)

    /** For tests: the store with the file store [files], which may have a smaller limit. */
    internal constructor(maxRuns: Int, files: InMemoryFileStore) : this(maxRuns) {
        this.files = files
    }

    /** The files of this store's runs, in memory: those of a finished run go first when room is needed, and a run's files go when the run is evicted. */
    override val fileStore: FileStore get() = files

    private class StoredApproval(
        val approvalId: String,
        val binding: ApprovalBinding,
        val expiresAt: Instant,
        var state: ApprovalState,
        var decidedBy: String? = null,
        var decidedAt: Instant? = null,
        var editedArguments: JsonObject? = null,
        var note: String? = null,
    ) {
        val reference: String = newReference()
    }

    private class MemoryRun(var snapshot: RunSnapshot) {
        val steps = LinkedHashMap<StepKey, StepRecord>()

        /** The whole text of a cut tool output, by the step whose end it came with. */
        val outputs = HashMap<StepKey, String>()
        val approvals = LinkedHashMap<String, StoredApproval>()

        /** The lease each step was started under, for a leased run. */
        val startEpochs = HashMap<StepKey, Long>()

        val record = MemoryRunRecord()

        var stop: StopRequest? = null
    }

    /** The lease row of a leased run, or of an id reserved for one; a run without a row was created outside any lease. */
    private class LeaseRow {
        var created = false
        var epoch = 0L
        var nonce: String? = null
        var untilMs = 0L
        var lastMs = 0L
    }

    private enum class StepChange { Start, Complete, Fail }

    private val runs = LinkedHashMap<String, MemoryRun>(16, 0.75f, true)

    /** Run id and approval id of each approval's reference; guarded by [runs]. */
    private val references = HashMap<String, Pair<String, String>>()

    /** The last version this store handed out, to any run; guarded by [runs]. */
    private var lastVersion = RunSnapshot.NO_VERSION

    /** Lease rows by run id, kept after their run is evicted; guarded by [runs]. */
    private val leases = HashMap<String, LeaseRow>()

    /** The stored totals that the calls of tools with a limit count toward, by key; guarded by [runs]. */
    private val totals = HashMap<String, LimitTotal>()

    internal var leaseTiming: LeaseTiming = LeaseTiming()

    init {
        require(maxRuns > 0) { "maxRuns must be positive." }
        require(maxStepsPerRun > 0) { "maxStepsPerRun must be positive." }
        require(maxApprovalsPerRun > 0) { "maxApprovalsPerRun must be positive." }
    }

    override suspend fun loadRun(runId: String): StoredRun? = synchronized(runs) {
        val run = runs[runId] ?: return null
        val now = clock.instant()
        StoredRun(
            run.snapshot,
            run.steps.values.sortedBy { it.runVersion },
            run.approvals.values.map { it.toRecord(now) },
        )
    }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> {
        require(limit > 0) { "limit must be positive; got $limit." }
        return synchronized(runs) {
            runs.values.asSequence()
                .map { it.snapshot }
                .filter { it.status != RunStatus.Finished && (afterRunId == null || it.runId > afterRunId) }
                .sortedBy { it.runId }
                .take(limit)
                .toList()
        }
    }

    override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> {
        require(limit > 0) { "limit must be positive; got $limit." }
        require(idempotencyKey == null || '\u0000' !in idempotencyKey) { "idempotencyKey must not hold a NUL character: no store finds a run by such a key." }
        return synchronized(runs) {
            runs.values.asSequence()
                .filter { run -> (afterRunId == null || run.snapshot.runId > afterRunId) && (status == null || run.snapshot.status == status) }
                .filter { run -> idempotencyKey == null || run.steps.values.any { stepColumns(it).idempotencyKey == idempotencyKey } }
                .map { it.snapshot }
                .sortedBy { it.runId }
                .take(limit)
                .toList()
        }
    }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be RunSnapshot.NO_VERSION (0) or a version returned by the store; got $expectedVersion."
        }
        val lease = leaseOf(this, runId)
        synchronized(runs) {
            val row = guard(runId, lease)
            if (expectedVersion == RunSnapshot.NO_VERSION) {
                runs[runId]?.let { throw conflict(runId, expectedVersion, it) }
                if (row != null && row.created) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound, expectedVersion, RunSnapshot.NO_VERSION)
                }
                makeRoom()
                val next = ++lastVersion
                val run = MemoryRun(RunSnapshot(runId, status, state, next))
                runs[runId] = run
                row?.created = true
                run.record.add(saveFact(null, status, next, epoch = row?.let { checkNotNull(lease).grant.epoch }), clock.millis())
                if (status == RunStatus.Finished) files.runFinished(runId)
                return next
            }
            val run = writable(runId, expectedVersion)
            if (status != RunStatus.Finished && !run.record.hasRoom()) throw recordFull(runId)
            val previous = run.snapshot.status
            val next = ++lastVersion
            run.snapshot = RunSnapshot(runId, status, state, next)
            run.stop?.let { stop -> if (!stop.seen && stop.seenBy(status, state)) run.stop = stop.withSeen(true) }
            val open = if (status == RunStatus.Finished) run.steps.values.count { it is StepRecord.Started }.toLong() else null
            run.record.add(saveFact(previous, status, next, state = state, openSteps = open), clock.millis())
            if (status == RunStatus.Finished) files.runFinished(runId)
            return next
        }
    }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Start, KeptEnd(intent, null), expectedVersion)

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Complete, keptEnd(result), expectedVersion)

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Fail, keptEnd(error), expectedVersion)

    override suspend fun stepOutput(runId: String, step: StepKey): String? = synchronized(runs) {
        val run = runs[runId] ?: return null
        run.outputs[step] ?: run.steps[step]?.let(::textInEnd)
    }

    override suspend fun limitTotal(key: String): LimitTotal = synchronized(runs) { totalOf(key) }

    override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal {
        requireCountable(key, amount)
        return synchronized(runs) {
            val total = totalOf(key)
            if (amount == 0L) total else LimitTotal(minOf(total.used + amount, LARGEST_TOTAL), total.held).also { totals[key] = it }
        }
    }

    private fun totalOf(key: String): LimitTotal = totals[key] ?: LimitTotal(0, 0)

    /** Checks that every one of [holds] fits, and holds nothing. */
    private fun requireRoom(runId: String, step: StepKey, holds: List<LimitHold>) {
        val full = holds.any { hold -> totalOf(hold.key).let { it.used + it.held + hold.amount > (hold.max ?: LARGEST_TOTAL) } }
        if (full) throw ExecutionConflictException(runId, ExecutionConflictReason.LimitReached, step = step)
    }

    /** Moves what the started step of [intent] holds to used, or drops it when the call took no effect. */
    private fun settle(intent: JsonElement?, used: Boolean) {
        for (hold in heldBy(intent)) {
            val total = totalOf(hold.key)
            totals[hold.key] = LimitTotal(if (used) total.used + hold.amount else total.used, maxOf(total.held - hold.amount, 0))
        }
    }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long {
        requireRecordedVersion(expectedVersion)
        require(approvalId.isNotBlank()) { "approvalId must not be blank; pass a new unique id such as a UUID." }
        require(runId == binding.runId) {
            "binding.runId '${binding.runId}' is not runId '$runId'; build the ApprovalBinding for the run that requests the approval."
        }
        require(clock.instant().isBefore(expiresAt)) {
            "expiresAt $expiresAt is not in the future; pass the instant until which the approved data stays valid."
        }
        val lease = leaseOf(this, runId)
        synchronized(runs) {
            guard(runId, lease)
            val run = writable(runId, expectedVersion)
            if (approvalId in run.approvals) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExists, approvalId = approvalId)
            }
            check(run.approvals.size < maxApprovalsPerRun) {
                "Run '$runId' already has maxApprovalsPerRun ($maxApprovalsPerRun) approvals. Raise maxApprovalsPerRun."
            }
            if (!run.record.hasRoom()) throw recordFull(runId)
            val next = ++lastVersion
            val approval = StoredApproval(approvalId, binding, expiresAt, ApprovalState.Pending)
            run.approvals[approvalId] = approval
            references[approval.reference] = runId to approvalId
            run.snapshot = run.snapshot.withVersion(next)
            run.record.add(approvalFact("approval.requested", binding.step, approvalId, next), clock.millis())
            return next
        }
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        decide(runId, approvalId, approved, decidedBy, null, null)

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject?,
    ): ApprovalRecord? {
        requireNote(note)
        require(approved || arguments == null) { "Only an approval takes changed arguments; decide without them." }
        return decide(runId, approvalId, approved, decidedBy, arguments, note)
    }

    override suspend fun approveWithArguments(
        runId: String,
        approvalId: String,
        arguments: JsonObject,
        decidedBy: String,
    ): ApprovalRecord? = decide(runId, approvalId, approved = true, decidedBy, arguments, null)

    private fun decide(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        edited: JsonObject?,
        note: String?,
    ): ApprovalRecord? {
        require(decidedBy.isNotBlank()) { "decidedBy must name who decided, such as the approver's principal id." }
        synchronized(runs) {
            val run = runs[runId] ?: return null
            val approval = run.approvals[approvalId] ?: return null
            if (run.snapshot.status == RunStatus.Finished) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, approvalId = approvalId)
            }
            if (!run.record.hasRoom()) throw recordFull(runId)
            val now = clock.instant()
            when (approval.state) {
                ApprovalState.Pending -> Unit
                ApprovalState.Expired -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
                else -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalDecided, approvalId = approvalId)
            }
            if (!now.isBefore(approval.expiresAt)) {
                approval.state = ApprovalState.Expired
                run.record.add(approvalFact("approval.expired", approval.binding.step, approvalId, run.snapshot.version), now.toEpochMilli())
                throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
            }
            approval.state = if (approved) ApprovalState.Approved else ApprovalState.Denied
            approval.decidedBy = decidedBy
            approval.decidedAt = now
            approval.editedArguments = edited
            approval.note = note
            val kind = if (approved) "approval.approved" else "approval.denied"
            run.record.add(approvalFact(kind, approval.binding.step, approvalId, run.snapshot.version), now.toEpochMilli())
            return approval.toRecord(now)
        }
    }

    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest {
        val asked = StopRequest(UUID.randomUUID().toString(), by, reason, resumable, Instant.ofEpochMilli(clock.millis()), seen = false)
        synchronized(runs) {
            val run = runs[runId] ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            val current = run.stop
            val status = run.snapshot.status
            if (current != null && (status == RunStatus.Finished || !current.givesWayTo(resumable))) return current
            if (status == RunStatus.Finished) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = run.snapshot.version)
            }
            val stored = asked.withSeen(resumable && status == RunStatus.Waiting)
            run.stop = stored
            // A full record must not keep a run from being stopped.
            if (run.record.hasRoom()) run.record.add(stored.fact(), stored.requestedAt.toEpochMilli())
            return stored
        }
    }

    override suspend fun stopRequest(runId: String): StopRequest? = synchronized(runs) { runs[runId]?.stop }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = synchronized(runs) {
        runs[runId]?.approvals?.get(approvalId)?.toRecord(clock.instant())
    }

    override suspend fun approvalReference(runId: String, approvalId: String): String? = synchronized(runs) {
        runs[runId]?.approvals?.get(approvalId)?.reference
    }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? = synchronized(runs) {
        val (runId, approvalId) = references[reference] ?: return null
        runs[runId]?.approvals?.get(approvalId)?.takeIf { it.reference == reference }?.toRecord(clock.instant())
    }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> {
        require(limit > 0) { "limit must be positive; got $limit." }
        return synchronized(runs) {
            val now = clock.instant()
            runs.entries.asSequence()
                .filter { (id, run) -> run.snapshot.status != RunStatus.Finished && (runId == null || id == runId) }
                .flatMap { (_, run) -> run.approvals.values.asSequence().map { it.toRecord(now) } }
                .filter { record ->
                    (tenant == null || record.binding.tenant == tenant) &&
                        (principal == null || record.binding.principal == principal) &&
                        (expiresBefore == null || record.expiresAt.toEpochMilli() < expiresBefore.toEpochMilli()) &&
                        (after == null || listingOrder.compare(record, after) > 0)
                }
                .sortedWith(listingOrder)
                .take(limit)
                .toList()
        }
    }

    override suspend fun now(): Instant = clock.instant()

    private val listingOrder = compareBy<ApprovalRecord>({ it.expiresAt.toEpochMilli() }, { it.binding.runId }, { it.approvalId })

    private suspend fun changeStep(runId: String, step: StepKey, change: StepChange, kept: KeptEnd, expectedVersion: Long): Long {
        requireRecordedVersion(expectedVersion)
        val payload = kept.payload
        val holds = if (change == StepChange.Start) limitHolds(payload) else emptyList()
        val lease = leaseOf(this, runId)
        synchronized(runs) {
            val row = guard(runId, lease)
            val existing = runs[runId]?.steps?.get(step)
            if (existing != null && repeats(existing, change, payload)) return existing.runVersion
            val run = writable(runId, expectedVersion)
            when (existing) {
                null -> check(run.steps.size < maxStepsPerRun) {
                    "Run '$runId' already has maxStepsPerRun ($maxStepsPerRun) step records. Raise maxStepsPerRun."
                }
                is StepRecord.Started -> if (change == StepChange.Start) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.StepOutcomeUnknown, step = step)
                } else if (change == StepChange.Fail && row != null && run.startEpochs[step] != lease?.grant?.epoch &&
                    writeLeaseLive(existing)
                ) {
                    // Only a failure can turn out wrong: what the starting worker sent may still land until this lease ends.
                    throw stepConflict(runId, ExecutionConflictReason.StepRunning, step, startedHere = false, writeLeaseEnd(existing))
                }
                is StepRecord.Completed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepCompleted, step = step)
                is StepRecord.Failed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepFailed, step = step)
            }
            if (change == StepChange.Start && run.stop?.open == true) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.StopRequested, step = step)
            }
            val used = if (change == StepChange.Start) usedApproval(run, payload) else null
            val unused = if (change == StepChange.Fail && existing == null) expiredUnused(run, step) else null
            // A step on record is a started one here, so this change ends it.
            if (existing == null && !run.record.hasRoom(1 + listOfNotNull(used, unused).size)) throw recordFull(runId)
            requireRoom(runId, step, holds)
            holds.forEach { hold -> totals[hold.key] = totalOf(hold.key).let { LimitTotal(it.used, it.held + hold.amount) } }
            if (existing != null) settle(existing.intent, used = change == StepChange.Complete)
            val ownerEnds = run.startEpochs[step]?.takeIf { row != null && existing != null }?.let { it == checkNotNull(lease).grant.epoch }
            val next = ++lastVersion
            run.steps.remove(step)
            if (row != null && change == StepChange.Start) run.startEpochs[step] = checkNotNull(lease).grant.epoch
            run.steps[step] = when (change) {
                StepChange.Start -> StepRecord.Started(step, payload, next).withStartedAt(clock.instant())
                StepChange.Complete -> StepRecord.Completed(step, existing?.intent, payload, next)
                StepChange.Fail -> StepRecord.Failed(step, existing?.intent, payload, next)
            }
            kept.output?.let { run.outputs[step] = it }
            run.snapshot = run.snapshot.withVersion(next)
            val kind = when (change) {
                StepChange.Start -> "step.started"
                StepChange.Complete -> "step.completed"
                StepChange.Fail -> "step.failed"
            }
            val at = clock.millis()
            run.record.add(stepFact(kind, step, payload, next, ownerEnds), at)
            used?.let { run.record.add(approvalFact("approval.used", step, it, next), at) }
            unused?.let { approval ->
                if (approval.state == ApprovalState.Pending) approval.state = ApprovalState.Expired
                run.record.add(approvalFact("approval.expired", step, approval.approvalId, next), at)
            }
            return next
        }
    }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T =
        runUnderLease(this, runId, leaseTiming, ::acquire, { renew(it) }, { release(it) }, block)

    override suspend fun checkRunLease(runId: String) {
        currentCoroutineContext().ensureActive()
        val lease = leaseOf(this, runId)
        if (lease != null && !lease.live) throw noLiveLease(runId)
        synchronized(runs) { guard(runId, lease) }
    }

    private fun acquire(runId: String, nonce: String): LeaseGrant = synchronized(runs) {
        val run = runs[runId]
        var row = leases[runId]
        if (row == null) {
            if (run != null) throw noLiveLease(runId)
            check(runs.size < maxRuns || runs.values.any { it.snapshot.status == RunStatus.Finished }) {
                "InMemoryExecutionStore holds maxRuns ($maxRuns) unfinished runs and never drops one, so run '$runId' " +
                    "was not leased. Finish runs or raise maxRuns."
            }
            row = LeaseRow()
            leases[runId] = row
        } else if (row.created && run == null) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        if (run?.snapshot?.status == RunStatus.Finished) throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished)
        val now = observe(row)
        if (row.nonce != null && now < row.untilMs) throw leaseHeld(runId, row.untilMs)
        val lost = row.nonce != null
        val previous = row.epoch
        row.epoch = Math.addExact(row.epoch, 1L)
        row.nonce = nonce
        row.untilMs = Math.addExact(now, leaseTiming.ttlMillis)
        if (run != null && run.record.hasRoom(if (lost) 2 else 1)) {
            if (lost) run.record.add(storeFact("lease.lost", "epoch" to previous), now)
            run.record.add(storeFact("lease.acquired", "epoch" to row.epoch), now)
        }
        LeaseGrant(runId, row.epoch, nonce)
    }

    private fun renew(grant: LeaseGrant): Unit = synchronized(runs) {
        val row = leases[grant.runId]
        if (row == null || !row.holds(grant)) throw noLiveLease(grant.runId)
        val now = observe(row)
        if (now >= row.untilMs) throw noLiveLease(grant.runId)
        row.untilMs = Math.addExact(now, leaseTiming.ttlMillis)
    }

    private fun release(grant: LeaseGrant): Unit = synchronized(runs) {
        val row = leases[grant.runId] ?: return
        if (!row.holds(grant)) return
        row.nonce = null
        row.untilMs = observe(row)
        val run = runs[grant.runId] ?: return
        if (run.snapshot.status != RunStatus.Finished && run.record.hasRoom()) {
            run.record.add(storeFact("lease.released", "epoch" to grant.epoch), row.untilMs)
        }
    }

    override suspend fun runRecord(runId: String): JsonObject {
        val (record, events, live) = synchronized(runs) {
            val run = runs[runId] ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            val now = clock.instant()
            val row = leases[runId]
            val asked = run.approvals.values.map { it.toRecord(now) }
            val live = RecordLiveness(
                leaseLive = row?.nonce != null && maxOf(row.lastMs, now.toEpochMilli()) < row.untilMs,
                stepLeaseLive = run.steps.values.any { it is StepRecord.Started && writeLeaseLive(it) },
                awaitingDecision = asked.any { it.state == ApprovalState.Pending },
                runFinished = run.snapshot.status == RunStatus.Finished,
                approvalExpired = expiredUndecided(asked, run.steps.values),
                atMs = now.toEpochMilli(),
            )
            Triple(run.record, run.record.events.toList(), live)
        }
        return runRecordJson(runId, record.recordId, COVERAGE_FROM_CREATION, events, live)
    }

    override suspend fun runConfigurations(runId: String): List<JsonObject?> = synchronized(runs) {
        val run = runs[runId] ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        configurationDocuments(runId, configurationsUsed(COVERAGE_FROM_CREATION, run.record.events), run.record.configurations)
    }

    override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
        val input = runEventInput(runId, eventId, event)
        val lease = leaseOf(this, runId)
        synchronized(runs) {
            guard(runId, lease)
            val run = runs[runId] ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            when (run.record.repeats(eventId, input)) {
                true -> return
                false -> throw recordConflict(runId)
                null -> Unit
            }
            if (run.snapshot.status == RunStatus.Finished) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, run.snapshot.version, run.snapshot.version)
            }
            if (!run.record.hasRoom()) throw recordFull(runId)
            run.record.add(input, clock.millis(), eventId)
        }
    }

    /** The approval a step's [intent] names, when it is an approved approval of [run]: starting the step uses it. */
    private fun usedApproval(run: MemoryRun, intent: JsonElement): String? {
        val id = ((intent as? JsonObject)?.get("approvalId") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return id.takeIf { run.approvals[it]?.state == ApprovalState.Approved }
    }

    /** The last approval asked for [step], which ends without a start, when nobody decided it, or nothing used it, in time. */
    private fun expiredUnused(run: MemoryRun, step: StepKey): StoredApproval? =
        run.approvals.values.lastOrNull { it.binding.step == step }?.takeIf {
            (it.state == ApprovalState.Pending || it.state == ApprovalState.Approved) && !clock.instant().isBefore(it.expiresAt)
        }

    /**
     * Checks, under the lock, that a change to [runId] may be made by a coroutine holding [lease]; returns the run's
     * lease row, or null for a run created outside any lease, which any coroutine may change.
     */
    private fun guard(runId: String, lease: RunLeaseElement?): LeaseRow? {
        val row = leases[runId] ?: return null
        if (lease == null || !lease.active || !row.holds(lease.grant)) throw noLiveLease(runId)
        if (observe(row) >= row.untilMs) throw noLiveLease(runId)
        return row
    }

    /** The columns of each step of [runId], in the order the steps changed; empty for a run this store does not have. */
    internal fun stepColumns(runId: String): Map<StepKey, StepColumns> =
        synchronized(runs) { runs[runId]?.steps?.mapValues { (_, record) -> stepColumns(record) }.orEmpty() }

    /** The text kept apart from the end of each step of [runId]; null for a step without one. */
    internal fun stepOutputs(runId: String): Map<StepKey, String?> =
        synchronized(runs) { runs[runId]?.let { run -> run.steps.mapValues { (step) -> run.outputs[step] } }.orEmpty() }

    /** Test seam: the number and nonce of the last lease of [runId], or null when it has no lease row. */
    internal fun leaseState(runId: String): Pair<Long, String?>? = synchronized(runs) { leases[runId]?.let { it.epoch to it.nonce } }

    /** Test seam: ends the lease of [runId] on the store's side, as a worker paused past its end would find it. */
    internal fun endLease(runId: String): Unit = synchronized(runs) { leases[runId]?.untilMs = 0 }

    private fun LeaseRow.holds(grant: LeaseGrant): Boolean = nonce == grant.nonce && epoch == grant.epoch

    /** The store's time in milliseconds, never earlier than any time this row was changed or checked at. */
    private fun observe(row: LeaseRow): Long {
        row.lastMs = maxOf(row.lastMs, clock.millis())
        return row.lastMs
    }

    /** Whether the lease in a started step's intent has not ended, so its call may still run; one with no readable end has not. */
    private fun writeLeaseLive(step: StepRecord): Boolean =
        writeLeaseText(step) != null && writeLeaseEnd(step)?.let(clock.instant()::isBefore) != false

    private fun writeLeaseEnd(step: StepRecord): Instant? = writeLeaseText(step)?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private fun writeLeaseText(step: StepRecord): String? =
        ((step.intent as? JsonObject)?.get("leaseUntil") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun repeats(existing: StepRecord, change: StepChange, payload: JsonElement): Boolean = when (change) {
        StepChange.Start -> false
        StepChange.Complete -> existing is StepRecord.Completed && existing.result == payload
        StepChange.Fail -> existing is StepRecord.Failed && existing.error == payload
    }

    private fun writable(runId: String, expectedVersion: Long): MemoryRun {
        val run = runs[runId]
        if (run == null || run.snapshot.status == RunStatus.Finished || run.snapshot.version != expectedVersion) {
            throw conflict(runId, expectedVersion, run)
        }
        return run
    }

    private fun conflict(runId: String, expectedVersion: Long, run: MemoryRun?): ExecutionConflictException =
        if (run?.snapshot?.status == RunStatus.Finished) {
            ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, expectedVersion, run.snapshot.version)
        } else {
            ExecutionConflictException(
                runId,
                ExecutionConflictReason.StaleVersion,
                expectedVersion,
                run?.snapshot?.version ?: RunSnapshot.NO_VERSION,
            )
        }

    private fun makeRoom() {
        if (runs.size < maxRuns) return
        val now = clock.millis()
        val finished = runs.entries.firstOrNull { (id, run) ->
            run.snapshot.status == RunStatus.Finished && leases[id].let { it == null || it.nonce == null || maxOf(it.lastMs, now) >= it.untilMs }
        }
        checkNotNull(finished) {
            "InMemoryExecutionStore holds maxRuns ($maxRuns) unfinished runs and never drops one. Finish runs or raise maxRuns."
        }
        runs.remove(finished.key)
        // Whether such a call ran is not known, so it counts.
        finished.value.steps.values.forEach { if (it is StepRecord.Started) settle(it.intent, used = true) }
        finished.value.approvals.values.forEach { references.remove(it.reference) }
        files.forgetRun(finished.key)
    }

    private fun requireRecordedVersion(expectedVersion: Long) {
        require(expectedVersion > RunSnapshot.NO_VERSION) {
            "expectedVersion must be a version returned by saveRun or a later change (1 or greater); got $expectedVersion. " +
                "Save the run first."
        }
    }

    private companion object {
        val random = java.security.SecureRandom()

        /** A new approval reference: 32 random bytes, base64url without padding, naming nothing about the approval. */
        fun newReference(): String {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }

    private fun StoredApproval.toRecord(now: Instant): ApprovalRecord = ApprovalRecord(
        approvalId,
        binding,
        expiresAt,
        if (state == ApprovalState.Pending && !now.isBefore(expiresAt)) ApprovalState.Expired else state,
        decidedBy,
        decidedAt,
    ).withEditedArguments(editedArguments).withNote(note)
}
