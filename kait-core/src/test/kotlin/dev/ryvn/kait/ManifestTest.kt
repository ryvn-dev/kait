@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ManifestTest {
    private class AuditMiddleware : AgentMiddleware<Unit>

    @Test
    fun `middlewareName defaults to the class name and the manifest numbers repeated names`() {
        val registered: MiddlewareBuilder<Unit>.() -> Unit = {
            use(AuditMiddleware())
            use(AuditMiddleware())
            use(object : AgentMiddleware<Unit> {})
            beforeModel { state -> state }
            beforeModel { state -> state }
            use(object : AgentMiddleware<Unit> { override val middlewareName: String = "named" })
        }
        val agent = createAgent {
            model = FakeModel.scripted("x")
            maxRetries = 0
            middleware(registered)
        }
        assertEquals("AuditMiddleware", AuditMiddleware().middlewareName)
        assertEquals(
            listOf("AuditMiddleware", "AuditMiddleware#2", "custom", "beforeModel", "beforeModel#2", "named"),
            agent.manifest()["middleware"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content },
        )
    }

    @Test
    fun `every builder carries the KaitDsl marker`() {
        listOf(AgentBuilder::class.java, MiddlewareBuilder::class.java, ToolsBuilder::class.java).forEach {
            assertTrue(it.isAnnotationPresent(KaitDsl::class.java), it.name)
        }
    }

    @Test
    fun `manifest describes tools middleware provider and limits`() {
        val agent = createAgent<Caller> {
            model = FakeModel.scripted("x")
            timeout = 30.seconds
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { input -> "sunny" }
                writeTool<CreateOrder>("purchase_create", "Create a purchase order", allow = { input, context -> if ((context.canOrder) && (true)) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { input, _, _ -> "created" }
            }
        }
        val manifest = agent.manifest()
        assertEquals(1, manifest["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(
            "kait.agent-manifest",
            manifest["kind"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "fake",
            manifest["model"]!!.jsonObject["providerKind"]!!.jsonPrimitive.content,
        )
        val tools = manifest["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals("get_weather", tools[0]["name"]!!.jsonPrimitive.content)
        assertEquals("false", tools[0]["writes"]!!.jsonPrimitive.content)
        assertEquals("false", tools[0]["allow"]!!.jsonPrimitive.content)
        assertEquals("purchase_create", tools[1]["name"]!!.jsonPrimitive.content)
        assertEquals("true", tools[1]["writes"]!!.jsonPrimitive.content)
        assertEquals("true", tools[1]["allow"]!!.jsonPrimitive.content)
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
            maxRetries = 0
            timeout = null
            tools {
                readTool<WeatherInput>("get_weather", "Get weather") { input -> "sunny" }
            }
        }
        val expected = """
            {
                "schemaVersion": 1,
                "kind": "kait.agent-manifest",
                "model": {
                    "providerKind": "fake"
                },
                "tools": [
                    {
                        "name": "get_weather",
                        "description": "Get weather",
                        "writes": false,
                        "parallel": false,
                        "allow": false,
                        "idempotencyKey": false,
                        "retryMaxAttempts": 1
                    }
                ],
                "middleware": [],
                "restrictions": [],
                "limits": {
                    "maxSteps": 8,
                    "maxParallelTools": 8,
                    "timeoutSeconds": null,
                    "maxProviderAttempts": 64,
                    "structuredRepairAttempts": 1,
                    "cleanupTimeoutSeconds": 10,
                    "throwOnToolError": false,
                    "retries": 0,
                    "modelCallTimeoutSeconds": null,
                    "toolCallTimeoutSeconds": null
                }
            }
        """.trimIndent()
        assertEquals(
            Json.parseToJsonElement(expected),
            Json.parseToJsonElement(agent.manifestJson()),
        )
    }
}
