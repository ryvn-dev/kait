@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant

internal const val EXECUTION_PAYLOAD_FORMAT: Int = 1

internal fun encodeRunPayload(state: JsonElement): String = envelope { put("state", state) }

internal fun decodeRunPayload(runId: String, payload: String): JsonElement =
    openEnvelope("run '$runId'", payload).required("state", "run '$runId'")

internal fun encodeStepPayload(record: StepRecord): String = envelope {
    record.intent?.let { put("intent", it) }
    when (record) {
        is StepRecord.Started -> Unit
        is StepRecord.Completed -> put("result", record.result)
        is StepRecord.Failed -> put("error", record.error)
    }
}

internal fun decodeStepRecord(runId: String, step: StepKey, state: String, runVersion: Long, payload: String): StepRecord {
    val what = "step '${step.id}' version ${step.version} of run '$runId'"
    val root = openEnvelope(what, payload)
    val intent = root["intent"]
    return when (state) {
        STEP_STARTED -> StepRecord.Started(step, root.required("intent", what), runVersion)
        STEP_COMPLETED -> StepRecord.Completed(step, intent, root.required("result", what), runVersion)
        STEP_FAILED -> StepRecord.Failed(step, intent, root.required("error", what), runVersion)
        else -> unknownValue(what, "state", state)
    }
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

internal fun decodeApprovalPayload(runId: String, approvalId: String, payload: String): StoredApprovalPayload {
    val what = "approval '$approvalId' of run '$runId'"
    val root = openEnvelope(what, payload)
    fun text(name: String): String = (root.required(name, what) as? JsonPrimitive)?.contentOrNull
        ?: error("Stored $what has no text field '$name'. The row was not written by this kait-store-jdbc; convert or delete it.")
    val stepVersion = (root.required("stepVersion", what) as? JsonPrimitive)?.intOrNull
        ?: error("Stored $what has no integer field 'stepVersion'. The row was not written by this kait-store-jdbc; convert or delete it.")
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
        Instant.parse(text("expiresAt")),
    )
}

internal fun encodeEditedArguments(arguments: JsonObject): String = envelope { put("arguments", arguments) }

internal fun decodeEditedArguments(runId: String, approvalId: String, column: String): JsonObject {
    val what = "changed arguments of approval '$approvalId' of run '$runId'"
    return openEnvelope(what, column).required("arguments", what) as? JsonObject
        ?: error("Stored $what are not a JSON object. The row was not written by this kait-store-jdbc; convert or delete it.")
}

internal fun runStatusColumn(status: RunStatus): String = when (status) {
    RunStatus.Running -> "running"
    RunStatus.Waiting -> "waiting"
    RunStatus.Finished -> RUN_FINISHED
}

internal fun runStatusOf(runId: String, column: String): RunStatus = when (column) {
    "running" -> RunStatus.Running
    "waiting" -> RunStatus.Waiting
    RUN_FINISHED -> RunStatus.Finished
    else -> unknownValue("run '$runId'", "status", column)
}

internal fun approvalStateColumn(state: ApprovalState): String = state.name.lowercase()

internal fun approvalStateOf(what: String, column: String): ApprovalState =
    ApprovalState.entries.firstOrNull { it.name.lowercase() == column } ?: unknownValue(what, "state", column)

internal const val RUN_FINISHED: String = "finished"
internal const val STEP_STARTED: String = "started"
internal const val STEP_COMPLETED: String = "completed"
internal const val STEP_FAILED: String = "failed"

private fun envelope(fields: JsonObjectBuilder.() -> Unit): String = buildJsonObject {
    put("format", EXECUTION_PAYLOAD_FORMAT)
    fields()
}.toString()

private fun openEnvelope(what: String, payload: String): JsonObject {
    val root = Json.parseToJsonElement(payload) as? JsonObject
    val format = (root?.get("format") as? JsonPrimitive)?.intOrNull
    check(root != null && format == EXECUTION_PAYLOAD_FORMAT) {
        "Stored $what has payload format $format, but this kait-store-jdbc reads only format $EXECUTION_PAYLOAD_FORMAT. " +
            "Use the kait-store-jdbc version that wrote it, or convert the row."
    }
    return root
}

private fun JsonObject.required(name: String, what: String): JsonElement =
    get(name) ?: error("Stored $what has no field '$name'. The row was not written by this kait-store-jdbc; convert or delete it.")

private fun unknownValue(what: String, column: String, value: String): Nothing =
    error("Stored $what has $column '$value', which this kait-store-jdbc does not know. Use the kait-store-jdbc version that wrote it, or convert the row.")
