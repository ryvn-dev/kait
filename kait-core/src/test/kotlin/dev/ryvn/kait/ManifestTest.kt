@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class ManifestTest {
    @Test
    fun `manifest describes tools middleware provider and limits`() {
        val agent = createAgent<Caller> {
            model = FakeModel.scripted("x")
            timeout = 30.seconds
            tools {
                tool<WeatherInput>("get_weather", "Get weather") { input -> "sunny" }
                capability<CreateOrder>("purchase.create", "Create a purchase order") {
                    authorization { input, context -> context.canOrder }
                    approval = Approval.Required
                    approve { input -> true }
                    idempotencyKey { input -> input.requestId }
                    execute { input -> "created" }
                }
            }
        }
        val manifest = agent.manifest()
        assertEquals(1, manifest["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(
            "kait.capability-manifest",
            manifest["kind"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "fake",
            manifest["model"]!!.jsonObject["providerKind"]!!.jsonPrimitive.content,
        )
        val tools = manifest["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals("get_weather", tools[0]["name"]!!.jsonPrimitive.content)
        assertEquals("read", tools[0]["effect"]!!.jsonPrimitive.content)
        assertEquals("false", tools[0]["authorization"]!!.jsonPrimitive.content)
        assertEquals("purchase.create", tools[1]["name"]!!.jsonPrimitive.content)
        assertEquals("write", tools[1]["effect"]!!.jsonPrimitive.content)
        assertEquals("true", tools[1]["authorization"]!!.jsonPrimitive.content)
        assertEquals("required", tools[1]["approval"]!!.jsonPrimitive.content)
        assertEquals("true", tools[1]["approvalHandler"]!!.jsonPrimitive.content)
        assertEquals("true", tools[1]["idempotencyKey"]!!.jsonPrimitive.content)
        val middleware = manifest["middleware"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("RetryMiddleware"),
            middleware.map { it["name"]!!.jsonPrimitive.content },
        )
        val limits = manifest["limits"]!!.jsonObject
        assertEquals("8", limits["maxSteps"]!!.jsonPrimitive.content)
        assertEquals("30", limits["timeoutSeconds"]!!.jsonPrimitive.content)
        assertEquals("64", limits["maxProviderAttempts"]!!.jsonPrimitive.content)
        assertEquals(manifest, Json.parseToJsonElement(agent.manifestJson()).jsonObject)
    }

    @Test
    fun `manifest snapshot is stable`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            retries = 0
            timeout = null
            tools {
                tool<WeatherInput>("get_weather", "Get weather") { input -> "sunny" }
            }
        }
        val expected = """
            {
                "schemaVersion": 1,
                "kind": "kait.capability-manifest",
                "model": {
                    "providerKind": "fake"
                },
                "tools": [
                    {
                        "name": "get_weather",
                        "description": "Get weather",
                        "effect": "read",
                        "authorization": false,
                        "approval": "not_required",
                        "approvalHandler": false,
                        "idempotencyKey": false,
                        "retryMaxAttempts": 1,
                        "gatePolicies": []
                    }
                ],
                "middleware": [],
                "policies": [],
                "limits": {
                    "maxSteps": 8,
                    "maxParallelTools": 8,
                    "timeoutSeconds": null,
                    "maxProviderAttempts": 64,
                    "structuredRepairAttempts": 1,
                    "cleanupTimeoutSeconds": 10,
                    "throwOnToolError": false
                }
            }
        """.trimIndent()
        assertEquals(
            Json.parseToJsonElement(expected),
            Json.parseToJsonElement(agent.manifestJson()),
        )
    }
}
