@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.DateTimeException
import java.time.Instant

internal const val EXECUTION_PAYLOAD_FORMAT: Int = 1

internal fun encodeRunPayload(state: JsonElement): String = envelope { put("state", state) }

internal fun decodeRunPayload(table: String, runId: String, payload: String): JsonElement =
    StoredRow(table, "run '$runId'").let { row -> row.open(payload, EXECUTION_PAYLOAD_FORMAT).required("state", row) }

internal fun encodeStepPayload(record: StepRecord): String = envelope {
    record.intent?.let { put("intent", it) }
    when (record) {
        is StepRecord.Started -> Unit
        is StepRecord.Completed -> put("result", record.result)
        is StepRecord.Failed -> put("error", record.error)
    }
}

internal fun decodeStepRecord(
    table: String,
    runId: String,
    step: StepKey,
    state: String,
    runVersion: Long,
    payload: String,
): StepRecord {
    val row = StoredRow(table, "step '${step.id}' version ${step.version} of run '$runId'")
    val root = row.open(payload, EXECUTION_PAYLOAD_FORMAT)
    val intent = root["intent"]
    return when (state) {
        STEP_STARTED -> StepRecord.Started(step, root.required("intent", row), runVersion)
        STEP_COMPLETED -> StepRecord.Completed(step, intent, root.required("result", row), runVersion)
        STEP_FAILED -> StepRecord.Failed(step, intent, root.required("error", row), runVersion)
        else -> row.unknownValue("state", state)
    }
}

/** The intent in the [payload] of a started step; null for one that cannot be read, which its run is deleted with all the same. */
internal fun startedIntent(payload: String): JsonElement? = try {
    (Json.parseToJsonElement(payload) as? JsonObject)?.get("intent")
} catch (_: SerializationException) {
    null
}

internal fun stepStateColumn(record: StepRecord): String = when (record) {
    is StepRecord.Started -> STEP_STARTED
    is StepRecord.Completed -> STEP_COMPLETED
    is StepRecord.Failed -> STEP_FAILED
}

internal fun encodeApprovalPayload(binding: ApprovalBinding, expiresAt: Instant): String = envelope {
    put("stepId", binding.step.id)
    put("stepVersion", binding.step.version)
    put("toolName", binding.toolName)
    put("argumentsHash", binding.argumentsHash)
    put("principal", binding.principal)
    put("tenant", binding.tenant)
    put("domainVersion", binding.domainVersion)
    put("expiresAt", expiresAt.toString())
}

internal class StoredApprovalPayload(val binding: ApprovalBinding, val expiresAt: Instant)

internal fun decodeApprovalPayload(table: String, runId: String, approvalId: String, payload: String): StoredApprovalPayload {
    val row = StoredRow(table, "approval '$approvalId' of run '$runId'")
    val root = row.open(payload, EXECUTION_PAYLOAD_FORMAT)
    fun text(name: String): String = (root.required(name, row) as? JsonPrimitive)?.contentOrNull
        ?: row.unreadable("has no text field '$name'")
    val stepVersion = (root.required("stepVersion", row) as? JsonPrimitive)?.intOrNull
        ?: row.unreadable("has no integer field 'stepVersion'")
    return StoredApprovalPayload(
        ApprovalBinding(
            runId = runId,
            step = StepKey(text("stepId"), stepVersion),
            toolName = text("toolName"),
            argumentsHash = text("argumentsHash"),
            principal = text("principal"),
            tenant = text("tenant"),
            domainVersion = text("domainVersion"),
        ),
        row.instant("expiresAt", text("expiresAt")),
    )
}

internal fun encodeEditedArguments(arguments: JsonObject): String = envelope { put("arguments", arguments) }

internal fun decodeEditedArguments(table: String, runId: String, approvalId: String, column: String): JsonObject {
    val row = StoredRow(table, "changed arguments of approval '$approvalId' of run '$runId'")
    return row.open(column, EXECUTION_PAYLOAD_FORMAT).required("arguments", row) as? JsonObject
        ?: row.unreadable("are not a JSON object")
}

/** The `stop_request` of a run: the request as it was made, without whether the run saw it, which its own column says. */
internal fun encodeStopRequest(request: StopRequest): String = buildJsonObject {
    put("v", STOP_REQUEST_FORMAT)
    put("id", request.id)
    put("by", request.by)
    request.reason?.let { put("reason", it) }
    put("ending", request.ending)
    put("atMs", request.requestedAt.toEpochMilli())
}.toString()

/** The request in the columns `stop_request` ([column]) and `stop_seen` ([seen]) of run [runId]. */
internal fun decodeStopRequest(table: String, runId: String, column: String, seen: String?): StopRequest {
    val row = StoredRow(table, "request to stop run '$runId'")
    val root = try {
        Json.parseToJsonElement(column) as? JsonObject
    } catch (malformed: SerializationException) {
        null
    } ?: row.unreadable("is ${column.length} characters that are not a JSON object")
    fun field(name: String) = root[name] as? JsonPrimitive
    fun text(name: String) = field(name)?.takeIf { it.isString }?.content
    if (field("v")?.intOrNull != STOP_REQUEST_FORMAT) row.unreadable("has format ${root["v"]}, and this kait-store-jdbc reads only $STOP_REQUEST_FORMAT")
    val id = text("id") ?: row.unreadable("has no text field 'id'")
    val by = text("by")?.takeIf { it.isNotBlank() } ?: row.unreadable("has no text field 'by'")
    val atMs = field("atMs")?.longOrNull ?: row.unreadable("has no whole number in 'atMs'")
    val resumable = when (val ending = text("ending")) {
        "finish" -> false
        "resumable" -> true
        else -> row.unknownValue("ending", ending ?: "")
    }
    return StopRequest(id, by, text("reason"), resumable, Instant.ofEpochMilli(atMs), seen == id)
}

private const val STOP_REQUEST_FORMAT: Int = 1

/** The `decided_at` of approval [approvalId], stored as an ISO instant. */
internal fun decodeDecidedAt(table: String, runId: String, approvalId: String, column: String): Instant =
    StoredRow(table, "approval '$approvalId' of run '$runId'").instant("decided_at", column)

internal fun runStatusColumn(status: RunStatus): String = when (status) {
    RunStatus.Running -> "running"
    RunStatus.Waiting -> "waiting"
    RunStatus.Finished -> RUN_FINISHED
}

internal fun runStatusOf(table: String, runId: String, column: String): RunStatus = when (column) {
    "running" -> RunStatus.Running
    "waiting" -> RunStatus.Waiting
    RUN_FINISHED -> RunStatus.Finished
    else -> StoredRow(table, "run '$runId'").unknownValue("status", column)
}

internal fun approvalStateColumn(state: ApprovalState): String = state.name.lowercase()

internal fun approvalStateOf(table: String, runId: String, approvalId: String, column: String): ApprovalState =
    ApprovalState.entries.firstOrNull { it.name.lowercase() == column }
        ?: StoredRow(table, "approval '$approvalId' of run '$runId'").unknownValue("state", column)

internal const val RUN_FINISHED: String = "finished"
internal const val STEP_STARTED: String = "started"
internal const val STEP_COMPLETED: String = "completed"
internal const val STEP_FAILED: String = "failed"

private fun envelope(fields: JsonObjectBuilder.() -> Unit): String = buildJsonObject {
    put("format", EXECUTION_PAYLOAD_FORMAT)
    fields()
}.toString()

/**
 * One stored row being read: [what] it is and the [table] it is in. Every refusal is KAIT-E217 and names both, with
 * the field, format or column that is wrong, and never the text of the payload.
 */
internal class StoredRow(private val table: String, private val what: String) {
    /** The payload object of a row written in one of [formats]; [KaitConfigurationException] KAIT-E217 for anything else. */
    fun open(payload: String, vararg formats: Int): JsonObject {
        val root = try {
            Json.parseToJsonElement(payload) as? JsonObject
        } catch (malformed: SerializationException) {
            null
        } ?: unreadable("has a payload of ${payload.length} characters that is not a JSON object")
        val recorded = (root["format"] as? JsonPrimitive)?.intOrNull
        if (recorded == null || recorded !in formats) {
            unreadable("has payload format $recorded, and this kait-store-jdbc reads only format ${formats.joinToString(" and ")}")
        }
        return root
    }

    fun instant(name: String, text: String): Instant = try {
        Instant.parse(text)
    } catch (malformed: DateTimeException) {
        unreadable("has no ISO instant in '$name'")
    }

    fun unknownValue(column: String, value: String): Nothing =
        unreadable("has $column '$value', which this kait-store-jdbc does not know")

    fun unreadable(problem: String): Nothing = throw KaitConfigurationException(
        "KAIT-E217",
        "Stored $what in table $table $problem, so it was not read. The row was written by another version of " +
            "kait-store-jdbc or by hand: use the version that wrote it, or convert or delete the row.",
    )
}

private fun JsonObject.required(name: String, row: StoredRow): JsonElement = get(name) ?: row.unreadable("has no field '$name'")
