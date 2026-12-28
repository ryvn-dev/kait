@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.records

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.Collections

/** The place of what differs from one call to the next though the runtime did the same. */
internal const val DOCUMENT: String = "<document>"
internal const val REFERENCE: String = "<reference>"
internal const val TIME: String = "<time>"

/** [store], which writes down every call it gets in the order it gets them, with what is stored and what comes back. */
internal class LoggedStore(private val store: ExecutionStore) : RunLeases, RunRecords, RunStops {
    private val leases = store as RunLeases
    private val records = store as RunRecords
    private val stops = store as RunStops
    private val written = Collections.synchronizedList(ArrayList<String>())

    /** The calls so far, one line each. */
    val lines: List<String> get() = synchronized(written) { written.toList() }

    /** The runs that were saved, the totals that were asked for and the configurations that were named, so far. */
    val runs: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val totals: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val configurations: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    fun write(line: String) {
        written += line
    }

    private suspend fun <T> logged(call: String, answer: (T) -> String = { it.toString() }, make: suspend () -> T): T =
        try {
            make().also { write("$call -> ${answer(it)}") }
        } catch (e: Throwable) {
            write("$call !! ${failure(e)}")
            throw e
        }

    override suspend fun loadRun(runId: String): StoredRun? = logged("loadRun $runId", { summary(it) }) { store.loadRun(runId) }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> =
        logged("listResumableRuns after $afterRunId", { runs -> runs.joinToString { it.runId } }) { store.listResumableRuns(limit, afterRunId) }

    override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
        logged("listRuns", { runs -> runs.joinToString { it.runId } }) { store.listRuns(limit, afterRunId, status, idempotencyKey) }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        runs += runId
        return logged("saveRun $runId $status $state at $expectedVersion") { store.saveRun(runId, status, state, expectedVersion) }
    }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        logged("startStep $runId ${step.shown} $intent at $expectedVersion") { store.startStep(runId, step, intent, expectedVersion) }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        logged("completeStep $runId ${step.shown} $result at $expectedVersion") { store.completeStep(runId, step, result, expectedVersion) }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        logged("failStep $runId ${step.shown} $error at $expectedVersion") { store.failStep(runId, step, error, expectedVersion) }

    override suspend fun stepOutput(runId: String, step: StepKey): String? =
        logged("stepOutput $runId ${step.shown}") { store.stepOutput(runId, step) }

    override suspend fun limitTotal(key: String): LimitTotal {
        totals += key
        return logged("limitTotal $key") { store.limitTotal(key) }
    }

    override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal =
        logged("addToLimitTotal $key $amount") { store.addToLimitTotal(key, amount) }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long = logged("requestApproval $runId $approvalId $binding until $expiresAt at $expectedVersion") {
        store.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion)
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        logged("decideApproval $runId $approvalId $approved by $decidedBy") { store.decideApproval(runId, approvalId, approved, decidedBy) }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? = logged("decideApproval $runId $approvalId $approved by $decidedBy with a rule") {
        store.decideApproval(runId, approvalId, approved, decidedBy, approvers)
    }

    override suspend fun approveWithArguments(runId: String, approvalId: String, arguments: JsonObject, decidedBy: String): ApprovalRecord? =
        logged("approveWithArguments $runId $approvalId $arguments by $decidedBy") {
            store.approveWithArguments(runId, approvalId, arguments, decidedBy)
        }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject?,
    ): ApprovalRecord? = logged("decideApproval $runId $approvalId $approved by $decidedBy noting '$note' with $arguments") {
        store.decideApproval(runId, approvalId, approved, decidedBy, note, arguments)
    }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? =
        logged("loadApproval $runId $approvalId") { store.loadApproval(runId, approvalId) }

    override suspend fun approvalReference(runId: String, approvalId: String): String? =
        logged("approvalReference $runId $approvalId", { if (it == null) "null" else REFERENCE }) { store.approvalReference(runId, approvalId) }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? =
        logged("approvalByReference") { store.approvalByReference(reference) }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> = logged("listApprovals", { "${it.size}" }) {
        store.listApprovals(limit, after, runId, tenant, principal, expiresBefore)
    }

    override suspend fun now(): Instant = logged("now") { store.now() }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T {
        write("withRunLease $runId")
        return logged("end of withRunLease $runId", { "ended" }) {
            leases.withRunLease(runId) {
                write("holds the lease of $runId")
                block()
            }
        }
    }

    override suspend fun checkRunLease(runId: String): Unit = logged("checkRunLease $runId", { "live" }) { leases.checkRunLease(runId) }

    override suspend fun runRecord(runId: String): JsonObject =
        logged("runRecord $runId", { "read" }) { records.runRecord(runId) }

    override suspend fun runConfigurations(runId: String): List<JsonObject?> =
        logged("runConfigurations $runId", { "${it.size}" }) { records.runConfigurations(runId) }

    override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
        ((event["data"] as? JsonObject)?.get("config") as? JsonPrimitive)?.let { configurations += it.content }
        logged("appendRunEvent $runId $eventId ${withoutDocument(event)}", { "recorded" }) { records.appendRunEvent(runId, eventId, event) }
    }

    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        logged("requestStop $runId by $by for $reason, resumable $resumable") { stops.requestStop(runId, by, reason, resumable) }

    override suspend fun stopRequest(runId: String): StopRequest? = logged("stopRequest $runId") { stops.stopRequest(runId) }

    companion object {
        /** [event] without the manifest it may bring, which names the version of Kait and is pinned by the tests of the manifest. */
        fun withoutDocument(event: JsonObject): JsonObject {
            val refs = event["refs"] as? JsonObject ?: return event
            if (refs["config"] !is JsonObject) return event
            return JsonObject(event + ("refs" to JsonObject(refs + ("config" to JsonPrimitive(DOCUMENT)))))
        }

        private fun summary(run: StoredRun?): String = when (run) {
            null -> "none"
            else -> "${run.run.status} version ${run.run.version}, steps ${run.steps.map { "${it.step.shown} ${kindOf(it)}" }}, " +
                "approvals ${run.approvals.map { it.state }}"
        }
    }
}

internal val StepKey.shown: String get() = "$id@$version"

internal fun kindOf(record: StepRecord): String = when (record) {
    is StepRecord.Started -> "started"
    is StepRecord.Completed -> "completed"
    is StepRecord.Failed -> "failed"
}

/** What a caller sees of [error]: its class, its code and message, and the same of its cause and of what was suppressed. */
internal fun failure(error: Throwable, depth: Int = 0): String {
    val code = (error as? KaitException)?.let { " ${it.code} ${it.outcome}" }.orEmpty()
    val own = "${error::class.simpleName}$code: ${error.message}"
    if (depth == 3) return own
    val cause = error.cause?.takeIf { it !== error }?.let { " <- ${failure(it, depth + 1)}" }.orEmpty()
    return own + cause + error.suppressed.joinToString("") { " + ${failure(it, depth + 1)}" }
}
