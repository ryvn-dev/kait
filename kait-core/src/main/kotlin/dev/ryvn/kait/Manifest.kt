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
                },
            )
        }
    }
    putJsonArray("middleware") {
        for (entry in middleware) {
            add(
                buildJsonObject {
                    put("name", entry::class.simpleName ?: "custom")
                },
            )
        }
    }
    putJsonArray("policies") {
        for (policy in policies) {
            add(buildJsonObject { put("name", policy.name) })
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

internal val manifestPrinter: Json = Json { prettyPrint = true }
