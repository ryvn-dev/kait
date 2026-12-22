@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * [store]'s calls made under [leaseContext], the context a run scope was opened in, so they carry the run lease the
 * scope was opened under and never a later one its caller holds.
 */
internal class LeasedStoreCalls(private val store: RunLeases, private val leaseContext: CoroutineContext) : RunLeases {
    private suspend fun <T> leased(call: suspend () -> T): T = withContext(leaseContext) { call() }

    override suspend fun loadRun(runId: String): StoredRun? = leased { store.loadRun(runId) }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> =
        leased { store.listResumableRuns(limit, afterRunId) }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        leased { store.saveRun(runId, status, state, expectedVersion) }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        leased { store.startStep(runId, step, intent, expectedVersion) }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        leased { store.completeStep(runId, step, result, expectedVersion) }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        leased { store.failStep(runId, step, error, expectedVersion) }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long = leased { store.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion) }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        leased { store.decideApproval(runId, approvalId, approved, decidedBy) }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? = leased { store.decideApproval(runId, approvalId, approved, decidedBy, approvers) }

    override suspend fun approveWithArguments(runId: String, approvalId: String, arguments: JsonObject, decidedBy: String): ApprovalRecord? =
        leased { store.approveWithArguments(runId, approvalId, arguments, decidedBy) }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = leased { store.loadApproval(runId, approvalId) }

    override suspend fun approvalReference(runId: String, approvalId: String): String? = leased { store.approvalReference(runId, approvalId) }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? = leased { store.approvalByReference(reference) }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> = leased { store.listApprovals(limit, after, runId, tenant, principal, expiresBefore) }

    override suspend fun now(): Instant = leased { store.now() }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String): Unit = leased { store.checkRunLease(runId) }
}

/**
 * Carried by the coroutines of a run scope over a store with run leases: the tool pipeline asks it before a managed
 * handler runs and before each retry, so a scope that lost its lease starts no call.
 */
internal class RunLeaseCheck(private val state: DurableRunState) : AbstractCoroutineContextElement(Key) {
    /** Throws [ExecutionConflictException] (KAIT-E126) when the scope's lease is not live, or the coroutine's cancellation. */
    suspend fun check(): Unit = state.checkLease()

    companion object Key : CoroutineContext.Key<RunLeaseCheck>
}
