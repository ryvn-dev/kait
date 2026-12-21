package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Clock
import java.time.Instant

/**
 * Bounded, thread-safe in-memory [ExecutionStore] for tests and single-process use; everything is lost on process exit.
 * Only finished runs are evicted, least recently used first: a full store of unfinished runs, or a run at its step or
 * approval bound, refuses the new record with [IllegalStateException] instead of forgetting an unknown outcome.
 * Versions come from one counter of the whole store, so a run created again under the id of an evicted one never gets
 * a version the evicted run had, and a writer still holding one gets a conflict.
 * It has no `clear`, unlike [InMemoryCheckpointer]: create a new store to start empty.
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
) : ExecutionStore {
    private class StoredApproval(
        val approvalId: String,
        val binding: ApprovalBinding,
        val expiresAt: Instant,
        var state: ApprovalState,
        var decidedBy: String? = null,
        var decidedAt: Instant? = null,
        var editedArguments: JsonObject? = null,
    ) {
        val reference: String = newReference()
    }

    private class MemoryRun(var snapshot: RunSnapshot) {
        val steps = LinkedHashMap<StepKey, StepRecord>()
        val approvals = LinkedHashMap<String, StoredApproval>()
    }

    private enum class StepChange { Start, Complete, Fail }

    private val runs = LinkedHashMap<String, MemoryRun>(16, 0.75f, true)

    /** Run id and approval id of each approval's reference; guarded by [runs]. */
    private val references = HashMap<String, Pair<String, String>>()

    /** The last version this store handed out, to any run; guarded by [runs]. */
    private var lastVersion = RunSnapshot.NO_VERSION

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

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be RunSnapshot.NO_VERSION (0) or a version returned by the store; got $expectedVersion."
        }
        synchronized(runs) {
            if (expectedVersion == RunSnapshot.NO_VERSION) {
                runs[runId]?.let { throw conflict(runId, expectedVersion, it) }
                makeRoom()
                val next = ++lastVersion
                runs[runId] = MemoryRun(RunSnapshot(runId, status, state, next))
                return next
            }
            val run = writable(runId, expectedVersion)
            val next = ++lastVersion
            run.snapshot = RunSnapshot(runId, status, state, next)
            return next
        }
    }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Start, intent, expectedVersion)

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Complete, result, expectedVersion)

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Fail, error, expectedVersion)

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
        synchronized(runs) {
            val run = writable(runId, expectedVersion)
            if (approvalId in run.approvals) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExists, approvalId = approvalId)
            }
            check(run.approvals.size < maxApprovalsPerRun) {
                "Run '$runId' already has maxApprovalsPerRun ($maxApprovalsPerRun) approvals. Raise maxApprovalsPerRun."
            }
            val next = ++lastVersion
            val approval = StoredApproval(approvalId, binding, expiresAt, ApprovalState.Pending)
            run.approvals[approvalId] = approval
            references[approval.reference] = runId to approvalId
            run.snapshot = run.snapshot.withVersion(next)
            return next
        }
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        decide(runId, approvalId, approved, decidedBy, null)

    override suspend fun approveWithArguments(
        runId: String,
        approvalId: String,
        arguments: JsonObject,
        decidedBy: String,
    ): ApprovalRecord? = decide(runId, approvalId, approved = true, decidedBy, arguments)

    private fun decide(runId: String, approvalId: String, approved: Boolean, decidedBy: String, edited: JsonObject?): ApprovalRecord? {
        require(decidedBy.isNotBlank()) { "decidedBy must name who decided, such as the approver's principal id." }
        synchronized(runs) {
            val run = runs[runId] ?: return null
            val approval = run.approvals[approvalId] ?: return null
            if (run.snapshot.status == RunStatus.Finished) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, approvalId = approvalId)
            }
            val now = clock.instant()
            when (approval.state) {
                ApprovalState.Pending -> Unit
                ApprovalState.Expired -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
                else -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalDecided, approvalId = approvalId)
            }
            if (!now.isBefore(approval.expiresAt)) {
                approval.state = ApprovalState.Expired
                throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
            }
            approval.state = if (approved) ApprovalState.Approved else ApprovalState.Denied
            approval.decidedBy = decidedBy
            approval.decidedAt = now
            approval.editedArguments = edited
            return approval.toRecord(now)
        }
    }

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

    private fun changeStep(runId: String, step: StepKey, change: StepChange, payload: JsonElement, expectedVersion: Long): Long {
        requireRecordedVersion(expectedVersion)
        synchronized(runs) {
            val existing = runs[runId]?.steps?.get(step)
            if (existing != null && repeats(existing, change, payload)) return existing.runVersion
            val run = writable(runId, expectedVersion)
            when (existing) {
                null -> check(run.steps.size < maxStepsPerRun) {
                    "Run '$runId' already has maxStepsPerRun ($maxStepsPerRun) step records. Raise maxStepsPerRun."
                }
                is StepRecord.Started -> if (change == StepChange.Start) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.StepOutcomeUnknown, step = step)
                }
                is StepRecord.Completed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepCompleted, step = step)
                is StepRecord.Failed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepFailed, step = step)
            }
            val next = ++lastVersion
            run.steps.remove(step)
            run.steps[step] = when (change) {
                StepChange.Start -> StepRecord.Started(step, payload, next).withStartedAt(clock.instant())
                StepChange.Complete -> StepRecord.Completed(step, existing?.intent, payload, next)
                StepChange.Fail -> StepRecord.Failed(step, existing?.intent, payload, next)
            }
            run.snapshot = run.snapshot.withVersion(next)
            return next
        }
    }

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
        val finished = runs.entries.firstOrNull { it.value.snapshot.status == RunStatus.Finished }
        checkNotNull(finished) {
            "InMemoryExecutionStore holds maxRuns ($maxRuns) unfinished runs and never drops one. Finish runs or raise maxRuns."
        }
        runs.remove(finished.key)
        finished.value.approvals.values.forEach { references.remove(it.reference) }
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
    ).withEditedArguments(editedArguments)
}
