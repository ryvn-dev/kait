@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the stores of one run threw, so the run can tell a store that failed from any other failure, whatever exception
 * type the store uses. A failure is known by itself or by its causes, which it keeps when the coroutines library or a
 * middleware wraps it in another exception.
 */
internal class StoreFailures {
    private val thrown = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>()))

    /** Runs store call [call] and remembers what it throws; a cancellation is not the store's. */
    suspend fun <T> noting(call: suspend () -> T): T =
        try {
            call()
        } catch (e: Exception) {
            if (e !is CancellationException) thrown += causesOf(e)
            throw e
        }

    /** True when [error], or any cause of it, is what a store call threw. */
    fun caused(error: Throwable): Boolean = causesOf(error).any { it in thrown }

    private fun causesOf(error: Throwable): Set<Throwable> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && seen.add(current)) current = current.cause
        return seen
    }
}

/** [store]'s calls, whose failures [failures] remembers. */
internal open class StoreCalls(private val store: ExecutionStore, private val failures: StoreFailures) : ExecutionStore {
    protected open suspend fun <T> made(call: suspend () -> T): T = failures.noting(call)

    override suspend fun loadRun(runId: String): StoredRun? = made { store.loadRun(runId) }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> =
        made { store.listResumableRuns(limit, afterRunId) }

    override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
        made { store.listRuns(limit, afterRunId, status, idempotencyKey) }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        made { store.saveRun(runId, status, state, expectedVersion) }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        made { store.startStep(runId, step, intent, expectedVersion) }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        made { store.completeStep(runId, step, result, expectedVersion) }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        made { store.failStep(runId, step, error, expectedVersion) }

    override suspend fun stepOutput(runId: String, step: StepKey): String? = made { store.stepOutput(runId, step) }

    override suspend fun limitTotal(key: String): LimitTotal = made { store.limitTotal(key) }

    override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal = made { store.addToLimitTotal(key, amount) }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long = made { store.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion) }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        made { store.decideApproval(runId, approvalId, approved, decidedBy) }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? = made { store.decideApproval(runId, approvalId, approved, decidedBy, approvers) }

    override suspend fun approveWithArguments(runId: String, approvalId: String, arguments: JsonObject, decidedBy: String): ApprovalRecord? =
        made { store.approveWithArguments(runId, approvalId, arguments, decidedBy) }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject?,
    ): ApprovalRecord? = made { store.decideApproval(runId, approvalId, approved, decidedBy, note, arguments) }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = made { store.loadApproval(runId, approvalId) }

    override suspend fun approvalReference(runId: String, approvalId: String): String? = made { store.approvalReference(runId, approvalId) }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? = made { store.approvalByReference(reference) }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> = made { store.listApprovals(limit, after, runId, tenant, principal, expiresBefore) }

    override suspend fun now(): Instant = made { store.now() }
}

/**
 * [store]'s calls made under [leaseContext], the context a run scope was opened in, so they carry the run lease the
 * scope was opened under and never a later one its caller holds.
 */
internal class LeasedStoreCalls(
    private val store: RunLeases,
    failures: StoreFailures,
    private val leaseContext: CoroutineContext,
) : StoreCalls(store, failures), RunLeases {
    override suspend fun <T> made(call: suspend () -> T): T = super.made { withContext(leaseContext) { call() } }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String): Unit = made { store.checkRunLease(runId) }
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
