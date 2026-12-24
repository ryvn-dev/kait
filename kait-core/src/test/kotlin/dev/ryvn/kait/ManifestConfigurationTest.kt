@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes

/** What the manifest says since schema version 2: enough to tell two configurations of an agent apart. */
class ManifestConfigurationTest {
    private val store = InMemoryExecutionStore()
    private val shop = Shop()

    private val anyInput = buildJsonObject { put("type", "object") }

    private fun JsonObject.tools(): Map<String, JsonObject> =
        getValue("tools").jsonArray.map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.contentOrNull

    @Test
    fun `each tool has its schema, where it comes from and the agent it hands work to`() {
        val imported = ToolsBuilder<Customer>().apply { externalTool("lookup", "Looks up", anyInput, writes = false) { _, _, _ -> "" } }
            .build().single().withOrigin(ToolOrigin.Mcp)
        val agent = createAgent<Customer> {
            model = FakeModel.scripted("x")
            executionStore = store
            tools {
                readTool<HotelSearch>("search_hotels", "Finds hotels") { _ -> "none" }
                externalTool("convert", "Converts", anyInput, writes = false) { _, _, _ -> "" }
                add(imported)
            }
            childAgent("stock", shop.child(store), "Reserves items") { _, _ -> ToolDecision.Allow }
        }

        val tools = agent.manifest().tools()
        assertEquals(
            mapOf("search_hotels" to "kait", "convert" to "external", "lookup" to "mcp", "stock" to "kait"),
            tools.mapValues { (_, tool) -> tool.text("origin") },
        )
        assertEquals(mapOf("stock" to JsonPrimitive("stock")), tools.mapNotNull { (name, tool) -> tool["delegatesTo"]?.let { name to it } }.toMap())
        assertEquals(anyInput, tools.getValue("convert")["parameters"])
        assertEquals(setOf("city"), tools.getValue("search_hotels").getValue("parameters").jsonObject.getValue("properties").jsonObject.keys)
    }

    @Test
    fun `a tool with another origin keeps its checks, its key and its approval`() = runBlocking {
        val declared = ToolsBuilder<Customer>().apply {
            writeTool<BookingRequest>(
                "book", "Books",
                allow = { request, _ -> if (request.price > 100) ToolDecision.Deny("too much") else ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
                approval = requireApproval({ _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes),
                parallel = true,
                timeout = 5.minutes,
            ) { request, _, _ -> "booked ${request.hotel}" }
        }.build().single()
        assertEquals(ToolOrigin.Kait, declared.origin)

        val moved = declared.withOrigin(ToolOrigin.External)

        assertEquals(ToolOrigin.External, moved.origin)
        fun told(tool: Tool) = listOf(tool.name, tool.description, tool.parameters, tool.writes, tool.retry, tool.parallel, tool.timeout, tool.approval)
        assertEquals(told(declared), told(moved))
        val alice = Customer("alice")
        fun request(price: Int) = buildJsonObject { put("hotel", "Grand"); put("price", price) }
        assertIs<ToolAdmission.Denied>(moved.admit(request(101), alice))
        assertEquals("book:Grand", assertIs<ToolAdmission.NeedsApproval>(moved.admit(request(60), alice)).declaredIdempotencyKey)
    }

    @Test
    fun `the manifest names the stores and what they can do`() {
        fun stores(execution: ExecutionStore?, conversation: Checkpointer?): List<String?> {
            val stores = createAgent { model = FakeModel.scripted("x"); executionStore = execution; checkpointer = conversation }
                .manifest().getValue("stores").jsonObject
            return listOf("execution", "leases", "records", "conversation", "conversationVersions").map { stores.text(it) }
        }
        val overwriting = object : Checkpointer {
            override suspend fun load(conversationId: String): List<Message> = emptyList()

            override suspend fun save(conversationId: String, messages: List<Message>) {}

            override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins
        }
        assertEquals(listOf(null, "false", "false", null, null), stores(null, null))
        assertEquals(
            listOf("InMemoryExecutionStore", "true", "true", "InMemoryCheckpointer", "compareAndSet"),
            stores(store, InMemoryCheckpointer()),
        )
        assertEquals(
            listOf("custom", "false", "false", "InMemoryConversationStore", "compareAndSet"),
            stores(object : ExecutionStore by store {}, ConversationStoreCheckpointer(InMemoryConversationStore())),
        )
        assertEquals(listOf("custom", "true", "false", "custom", "lastWriterWins"), stores(object : RunLeases by store {}, overwriting))
    }

    @Test
    fun `the manifest has the model's name when the model says it`() {
        val named = object : ChatModel by FakeModel.scripted("x") {
            override val modelName: String = "small-1"
        }
        fun model(model: ChatModel) = createAgent(model) {}.manifest().getValue("model").jsonObject
        assertEquals(JsonObject(mapOf("providerKind" to JsonPrimitive("fake"), "name" to JsonPrimitive("small-1"))), model(named))
        assertEquals(JsonNull, model(FakeModel.scripted("x"))["name"])
    }

    @Test
    fun `the manifest names the version of Kait that made it`() {
        val version = Regex("""\n    version = "(.+)"""").find(File("../build.gradle.kts").readText())!!.groupValues[1]
        assertEquals(version, createAgent(FakeModel.scripted("x")) {}.manifest().text("kaitVersion"))
    }

    @Test
    fun `two builds of one agent have the same manifest, and a changed schema, limit or store another one`() {
        fun hash(limit: Int = 8, execution: ExecutionStore? = store, tool: ToolsBuilder<Unit>.() -> Unit = { readTool<HotelSearch>("find", "Finds") { _ -> "" } }) =
            canonicalArgumentsHash(createAgent { model = FakeModel.scripted("x"); maxSteps = limit; executionStore = execution; tools(tool) }.manifest())
        assertEquals(hash(), hash(execution = InMemoryExecutionStore()))
        val changed = listOf(hash(limit = 9), hash(execution = null), hash { readTool<BookingRequest>("find", "Finds") { _ -> "" } })
        assertEquals(3, changed.toSet().size)
        changed.forEach { assertNotEquals(hash(), it) }
    }
}
