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
    providerKind: String,
    tools: List<Tool>,
    middleware: List<AgentMiddleware<*>>,
    maxSteps: Int,
    maxParallelTools: Int,
    timeout: Duration?,
    maxProviderAttempts: Int,
    structuredRepairAttempts: Int,
    cleanupTimeout: Duration?,
    throwOnToolError: Boolean,
    restrictions: List<String> = emptyList(),
    retries: Int = 3,
    modelCallTimeout: Duration? = null,
    toolCallTimeout: Duration? = null,
): JsonObject = buildJsonObject {
    put("schemaVersion", 1)
    put("kind", "kait.agent-manifest")
    putJsonObject("model") {
        put("providerKind", providerKind)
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
    }
}

/** [limit] in seconds, with its fraction when it has one, so that a limit of 500 milliseconds does not read as 0. */
private fun seconds(limit: Duration?): JsonPrimitive = when {
    limit == null -> JsonNull
    limit.inWholeSeconds.seconds == limit -> JsonPrimitive(limit.inWholeSeconds)
    else -> JsonPrimitive(limit.toDouble(DurationUnit.SECONDS))
}

internal val manifestPrinter: Json = Json { prettyPrint = true }
