package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Duration

internal fun capabilityManifest(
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
    policies: List<ToolPolicy<*>> = emptyList(),
): JsonObject = buildJsonObject {
    put("schemaVersion", 1)
    put("kind", "kait.capability-manifest")
    putJsonObject("model") {
        put("providerKind", providerKind)
    }
    putJsonArray("tools") {
        for (tool in tools) {
            add(
                buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("effect", tool.capability.effect.name.lowercase())
                    put("authorization", tool.capability.hasAuthorization)
                    put(
                        "approval",
                        if (tool.capability.approval == Approval.Required) {
                            "required"
                        } else {
                            "not_required"
                        },
                    )
                    put("approvalHandler", tool.capability.hasApprovalHandler)
                    put("idempotencyKey", tool.capability.hasIdempotencyKey)
                    put(
                        "retryMaxAttempts",
                        (tool.retry as? ToolRetryPolicy.Transient)?.maxAttempts ?: 1,
                    )
                    putJsonArray("gatePolicies") {
                        for (policy in policies) {
                            add(kotlinx.serialization.json.JsonPrimitive(policy.name))
                        }
                    }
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
    putJsonArray("policies") {
        for (name in disambiguated(policies.map { it.name })) {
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
    }
}

private fun disambiguated(names: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return names.map { name ->
        val count = (seen[name] ?: 0) + 1
        seen[name] = count
        if (count == 1) name else "$name#$count"
    }
}

internal val manifestPrinter: Json = Json { prettyPrint = true }
