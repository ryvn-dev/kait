package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

@OptIn(ExperimentalKaitApi::class)
internal fun agentManifest(
    model: ChatModel,
    tools: List<Tool>,
    middleware: List<AgentMiddleware<*>>,
    maxSteps: Int,
    maxParallelTools: Int,
    timeout: Duration?,
    maxProviderAttempts: Int,
    structuredRepairAttempts: Int,
    maxReasks: Int,
    cleanupTimeout: Duration?,
    throwOnToolError: Boolean,
    restrictions: List<String> = emptyList(),
    retries: Int = 3,
    modelCallTimeout: Duration? = null,
    toolCallTimeout: Duration? = null,
    maxToolOutputChars: Int? = null,
): JsonObject = buildJsonObject {
    put("schemaVersion", 2)
    put("kind", "kait.agent-manifest")
    putJsonObject("model") {
        put("providerKind", model.providerKind)
        put("name", model.modelName)
    }
    putJsonArray("tools") {
        for (tool in tools) {
            add(
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("writes", tool.writes)
                    put("parallel", tool.parallel)
                    put("allow", tool.hasAllow)
                    put("idempotencyKey", tool.hasIdempotencyKey)
                    put(
                        "retryMaxAttempts",
                        (tool.retry as? ToolRetryPolicy.Transient)?.maxAttempts ?: 1,
                    )
                    tool.timeout?.let { put("timeoutSeconds", seconds(it)) }
                    tool.approval?.let { approval ->
                        putJsonObject("approval") {
                            put("conditional", approval.conditional)
                            put("counts", if (approval.cumulative) "turn" else "call")
                            put("editable", approval.editable)
                            put("approverRule", true)
                        }
                    }
                    put("parameters", tool.parameters)
                    put("origin", tool.origin.name.lowercase())
                },
            )
        }
    }
    putJsonArray("middleware") {
        val seen = mutableMapOf<String, Int>()
        for (entry in middleware) {
            val base = entry.middlewareName
            val count = (seen[base] ?: 0) + 1
            seen[base] = count
            add(
                buildJsonObject {
                    put("name", if (count == 1) base else "$base#$count")
                },
            )
        }
    }
    putJsonArray("restrictions") {
        for (name in restrictions) {
            add(buildJsonObject { put("name", name) })
        }
    }
    putJsonObject("limits") {
        put("maxSteps", maxSteps)
        put("maxParallelTools", maxParallelTools)
        put("timeoutSeconds", seconds(timeout))
        put("maxProviderAttempts", maxProviderAttempts)
        put("structuredRepairAttempts", structuredRepairAttempts)
        put("cleanupTimeoutSeconds", seconds(cleanupTimeout))
        put("throwOnToolError", throwOnToolError)
        put("retries", retries)
        put("modelCallTimeoutSeconds", seconds(modelCallTimeout))
        put("toolCallTimeoutSeconds", seconds(toolCallTimeout))
        put("maxToolOutputChars", maxToolOutputChars)
        // Each limit that is set, with what it counts over: a call, a reply, an invocation (one invoke, start or resume), a turn
        // or, for storedKey, every run that counts toward one key of the execution store.
        putJsonArray("declared") {
            fun limit(name: String, scope: String, max: JsonPrimitive) {
                if (max == JsonNull) return
                add(
                    buildJsonObject {
                        put("name", name)
                        put("scope", scope)
                        put("max", max)
                    },
                )
            }
            limit("maxSteps", "turn", JsonPrimitive(maxSteps))
            limit("maxParallelTools", "reply", JsonPrimitive(maxParallelTools))
            limit("timeoutSeconds", "invocation", seconds(timeout))
            limit("maxProviderAttempts", "turn", JsonPrimitive(maxProviderAttempts))
            limit("structuredRepairAttempts", "invocation", JsonPrimitive(structuredRepairAttempts))
            limit("maxReasks", "turn", JsonPrimitive(maxReasks))
            limit("cleanupTimeoutSeconds", "invocation", seconds(cleanupTimeout))
            limit("retries", "call", JsonPrimitive(retries))
            limit("modelCallTimeoutSeconds", "call", seconds(modelCallTimeout))
            limit("toolCallTimeoutSeconds", "call", seconds(toolCallTimeout))
            limit("maxToolOutputChars", "call", JsonPrimitive(maxToolOutputChars))
            for (tool in tools) {
                tool.limits.forEachIndexed { index, declared ->
                    add(
                        buildJsonObject {
                            put("name", limitName(tool.name, index))
                            put("scope", "storedKey")
                            put("max", declared.max)
                            declared.because?.let { put("because", it) }
                        },
                    )
                }
            }
        }
    }
}

/** [limit] in seconds, with its fraction when it has one, so that a limit of 500 milliseconds does not read as 0. */
private fun seconds(limit: Duration?): JsonPrimitive = when {
    limit == null -> JsonNull
    limit.inWholeSeconds.seconds == limit -> JsonPrimitive(limit.inWholeSeconds)
    else -> JsonPrimitive(limit.toDouble(DurationUnit.SECONDS))
}

internal val manifestPrinter: Json = Json { prettyPrint = true }
