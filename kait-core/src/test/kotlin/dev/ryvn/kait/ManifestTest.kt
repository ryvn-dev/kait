@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.KAIT_VERSION
import dev.ryvn.kait.core.openPoints
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
    fun `the manifest says which middleware is Kait's own and which the application wrote`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            middleware {
                use(modelCallLimitMiddleware(9))
                use(AuditMiddleware())
                wrapToolCall { request, _, next -> next(request) }
            }
        }
        assertEquals(
            listOf("ModelCallLimitMiddleware" to "kait", "AuditMiddleware" to "custom", "wrapToolCall" to "hook", "RetryMiddleware" to "kait"),
            agent.manifest().getValue("middleware").jsonArray.map { it.jsonObject }
                .map { it.getValue("name").jsonPrimitive.content to it["origin"]?.jsonPrimitive?.content },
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
        assertEquals(2, manifest["schemaVersion"]!!.jsonPrimitive.content.toInt())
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

    /** Every limit an agent can declare, set. */
    private fun limited(store: ExecutionStore): Agent<Customer> = createAgent<Customer> {
        model = FakeModel.scripted("x")
        executionStore = store
        timeout = 30.seconds
        modelCallTimeout = 10.seconds
        toolCallTimeout = 500.milliseconds
        middleware {
            use(modelCallLimitMiddleware(9))
            use(toolCallLimitMiddleware(12))
            use(toolCallLimitMiddleware("search_hotels", 3))
            use(budgetMiddleware(maxTokens = 5_000, maxCost = 0.5, pricing = TokenPricing(1.0, 2.0)))
            use(toolCallLimitMiddleware(20))
            use(budgetMiddleware(maxTokens = 7_000, key = { customer -> customer.principal }))
        }
        tools {
            readTool<HotelSearch>("search_hotels", "Find hotels") { _ -> "none" }
            fun booking(name: String, approval: ToolApproval<BookingRequest, Customer>) = writeTool<BookingRequest>(
                name, "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> request.hotel },
                approval = approval,
            ) { _, _, _ -> "booked" }
            writeTool<BookingRequest>(
                "capped", "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> request.hotel },
                limits = listOf(limitTotal(100, key = { _, customer -> customer.principal }, amount = { request, _ -> request.price.toLong() }, "Too much.")),
            ) { _, _, _ -> "booked" }
            booking("always", requireApproval({ _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes))
            booking(
                "each",
                requireApproval({ _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes, editable = true, onlyWhen = { request, _ -> request.price > 100 }),
            )
            booking(
                "total",
                requireApproval(
                    { _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes,
                    because = { request, earlier -> "${(earlier + request).sumOf { it.price }} in total" },
                    onlyWhen = { request, _, earlier -> (earlier + request).sumOf { it.price } > 100 },
                ),
            )
        }
    }

    private fun declared(agent: Agent<*>): List<Triple<String, String, String>> =
        agent.manifest().getValue("limits").jsonObject.getValue("declared").jsonArray.map { it.jsonObject }.map { limit ->
            Triple(limit.getValue("name").jsonPrimitive.content, limit.getValue("scope").jsonPrimitive.content, limit.getValue("max").jsonPrimitive.content)
        }

    @Test
    fun `the manifest says for each tool whether a person is needed and what the rule counts over`() {
        val approvals = limited(InMemoryExecutionStore()).manifest().getValue("tools").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["approval"]?.jsonObject?.mapValues { (_, value) -> value.jsonPrimitive.content } }

        assertEquals(
            mapOf(
                "search_hotels" to null,
                "capped" to null,
                "always" to mapOf("conditional" to "false", "counts" to "call", "editable" to "false", "approverRule" to "true"),
                "each" to mapOf("conditional" to "true", "counts" to "call", "editable" to "true", "approverRule" to "true"),
                "total" to mapOf("conditional" to "true", "counts" to "turn", "editable" to "false", "approverRule" to "true"),
            ),
            approvals,
        )
    }

    @Test
    fun `the limits of the middleware are declared with what they are set to`() {
        assertEquals(
            listOf(
                Triple("modelCalls#1", "turn", "9"),
                Triple("toolCalls#1", "turn", "12"),
                Triple("toolCalls:search_hotels#1", "turn", "3"),
                Triple("budgetTokens#1", "turn", "5000"),
                Triple("budgetCost#1", "turn", "0.5"),
                Triple("toolCalls#2", "turn", "20"),
                Triple("budgetTotalTokens#1", "storedKey", "7000"),
            ),
            declared(limited(InMemoryExecutionStore())).takeLast(7),
        )
    }

    @Test
    fun `a limit over every run is declared with its tool, its maximum and its text`() {
        val limits = limited(InMemoryExecutionStore()).manifest().getValue("limits").jsonObject.getValue("declared").jsonArray
        assertEquals(
            Json.parseToJsonElement("""{"name": "total:capped#1", "scope": "storedKey", "max": 100, "because": "Too much."}"""),
            limits.single { it.jsonObject["name"]?.jsonPrimitive?.content == "total:capped#1" },
        )
    }

    @Test
    fun `the table of limits names every declared limit with the scope the manifest gives it`() {
        val section = File("../docs/production.md").readText().substringAfter("### What each limit counts over\n").substringBefore("\nBuilt-in middleware")
        val table = section.lines().filter { it.startsWith("| `") }.map { row -> row.split("|").map { it.trim() } }
            .filter { it[3].startsWith("`") }.associate { it[3].trim('`') to it[2].trim('`') }

        assertEquals(
            table,
            declared(limited(InMemoryExecutionStore()))
                .associate { (name, scope) -> name.replace(Regex(":(search_hotels|capped)"), ":<tool>").replace(Regex("#[0-9]+$"), "#n") to scope },
        )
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
                "schemaVersion": 2,
                "kind": "kait.agent-manifest",
                "model": {
                    "providerKind": "fake",
                    "name": null
                },
                "tools": [
                    {
                        "name": "get_weather",
                        "description": "Get weather",
                        "writes": false,
                        "parallel": false,
                        "allow": false,
                        "idempotencyKey": false,
                        "retryMaxAttempts": 1,
                        "parameters": {
                            "type": "object",
                            "properties": {"city": {"type": "string"}},
                            "required": ["city"],
                            "additionalProperties": false
                        },
                        "origin": "kait"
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
                    "toolCallTimeoutSeconds": null,
                    "maxToolOutputChars": 80000,
                    "declared": [
                        {"name": "maxSteps", "scope": "turn", "max": 8},
                        {"name": "maxParallelTools", "scope": "reply", "max": 8},
                        {"name": "maxProviderAttempts", "scope": "turn", "max": 64},
                        {"name": "structuredRepairAttempts", "scope": "invocation", "max": 1},
                        {"name": "maxReasks", "scope": "turn", "max": 2},
                        {"name": "cleanupTimeoutSeconds", "scope": "invocation", "max": 10},
                        {"name": "retries", "scope": "call", "max": 0},
                        {"name": "maxToolOutputChars", "scope": "call", "max": 80000}
                    ]
                },
                "stores": {
                    "execution": null,
                    "leases": false,
                    "records": false,
                    "files": "InMemoryFileStore",
                    "conversation": null,
                    "conversationVersions": null
                },
                "kaitVersion": "$KAIT_VERSION",
                "notEstablished": [
                    {
                        "id": "outside-the-agent",
                        "where": [],
                        "class": "lost",
                        "says": "${openPoints.last().says}",
                        "faults": []
                    }
                ]
            }
        """.trimIndent()
        assertEquals(
            Json.parseToJsonElement(expected),
            Json.parseToJsonElement(agent.manifestJson()),
        )
    }
}
