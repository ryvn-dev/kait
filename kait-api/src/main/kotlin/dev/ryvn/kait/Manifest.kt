package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration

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
        if (timeout == null) {
            put("timeoutSeconds", null as String?)
        } else {
            put("timeoutSeconds", timeout.inWholeSeconds)
        }
        put("maxProviderAttempts", maxProviderAttempts)
        put("structuredRepairAttempts", structuredRepairAttempts)
        if (cleanupTimeout == null) {
            put("cleanupTimeoutSeconds", null as String?)
        } else {
            put("cleanupTimeoutSeconds", cleanupTimeout.inWholeSeconds)
        }
        put("throwOnToolError", throwOnToolError)
        put("retries", retries)
        if (modelCallTimeout == null) {
            put("modelCallTimeoutSeconds", null as String?)
        } else {
            put("modelCallTimeoutSeconds", modelCallTimeout.inWholeSeconds)
        }
    }
}


internal val manifestPrinter: Json = Json { prettyPrint = true }
