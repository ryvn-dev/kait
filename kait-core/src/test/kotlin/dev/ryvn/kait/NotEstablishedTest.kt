@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.openPoints
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What the manifest says an agent leaves open: for each row one agent that has it and one that does not. */
class NotEstablishedTest {
    /** What the row shown for one setup is about, and a setup that differs in the row's condition alone. */
    private class Row(
        val id: String,
        val where: List<String>,
        val shown: AgentBuilder<Customer>.() -> Unit,
        val absent: AgentBuilder<Customer>.() -> Unit,
    )

    private val store = InMemoryExecutionStore()
    private val anyInput = buildJsonObject { put("type", "object") }

    private fun agent(setup: AgentBuilder<Customer>.() -> Unit): Agent<Customer> = createAgent<Customer> {
        model = FakeModel.scripted("x")
        setup()
    }

    private fun rows(agent: Agent<*>): Map<String, JsonObject> =
        agent.manifest().getValue("notEstablished").jsonArray.map { it.jsonObject }.associateBy { it.text("id") }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.texts(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun AgentBuilder<Customer>.kept(by: ExecutionStore = store) {
        executionStore = by
    }

    private fun AgentBuilder<Customer>.reads() = tools { readTool<HotelSearch>("find", "Finds") { _ -> "none" } }

    private fun AgentBuilder<Customer>.pays(approval: ToolsBuilder<Customer>.() -> ToolApproval<BookingRequest, Customer>? = { null }) = tools {
        writeTool<BookingRequest>(
            "pay", "Pays", { _, _ -> ToolDecision.Allow }, idempotencyKey = { request, _ -> request.hotel }, approval = approval(),
        ) { _, _, _ -> "paid" }
    }

    private fun AgentBuilder<Customer>.paysAnew() = tools {
        writeTool<BookingRequest>("pay", "Pays", { _, _ -> ToolDecision.Allow }, WriteRepeat.NewWrite) { _, _, _ -> "paid" }
    }

    private fun AgentBuilder<Customer>.brings(origin: ToolOrigin, writes: Boolean = true) {
        val brought = ToolsBuilder<Customer>().apply {
            externalTool("pay", "Pays", anyInput, writes, { _, _ -> ToolDecision.Allow }, { _, _ -> "p1" }) { _, _, _ -> "paid" }
        }.build().single()
        tools { add(brought.withOrigin(origin)) }
    }

    private fun ToolsBuilder<Customer>.asked(because: Boolean): ToolApproval<BookingRequest, Customer> = if (because) {
        requireApproval(
            { _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes,
            because = { _, _ -> "over 100 in this turn" },
            onlyWhen = { request, _, earlier -> earlier.sumOf { it.price } + request.price > 100 },
        )
    } else {
        requireApproval(
            { _, c -> c.principal }, { _, _ -> "acme" }, { _, _ -> "v1" }, { _, _ -> true }, 30.minutes,
            onlyWhen = { request, _ -> request.price > 100 },
        )
    }

    private fun answering(): AgentBuilder<Customer>.() -> Unit = { middleware { wrapToolCall { request, _, next -> next(request) } } }

    /** Middleware that never answers for a tool: Kait's own, and a hook of the builder's block that is another one. */
    private fun observing(): AgentBuilder<Customer>.() -> Unit = {
        middleware {
            use(modelCallLimitMiddleware(9))
            use(toolCallLimitMiddleware(9))
            beforeModel { state -> state }
        }
    }

    private class LastWins : Checkpointer {
        override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins

        override suspend fun load(conversationId: String): List<Message> = emptyList()

        override suspend fun save(conversationId: String, messages: List<Message>) {}
    }

    private class NoLeases(store: InMemoryExecutionStore) : RunRecords by store

    private class NoRecords(store: InMemoryExecutionStore) : RunLeases by store

    private val rows = listOf(
        Row("write-end-needs-a-person", listOf("pay"), { kept(); reads(); pays() }, { kept(); reads() }),
        Row("no-store", listOf("pay"), { pays() }, { kept(); pays() }),
        Row("new-write-each-time", listOf("pay"), { paysAnew() }, { pays() }),
        Row("key-lifetime", listOf("pay"), { pays() }, { paysAnew() }),
        Row("approval-condition", listOf("pay"), { kept(); pays { asked(because = false) } }, { kept(); pays { asked(because = true) } }),
        Row("recorded-results-are-readable", listOf("pay"), { kept(); pays { asked(because = true) } }, { kept(); pays() }),
        Row("no-leases", listOf("NoLeases"), { kept(NoLeases(store)) }, { kept() }),
        Row("no-records", listOf("NoRecords"), { kept(NoRecords(store)) }, { kept() }),
        Row("conversation-two-instances", listOf("LastWins"), { checkpointer = LastWins() }, { checkpointer = InMemoryCheckpointer() }),
        Row(
            "model-path-unmanaged", listOf("find", "wrapToolCall"),
            { reads(); answering()(); middleware { use(budgetMiddleware(maxTokens = 100)) } }, { reads(); answering()() },
        ),
        Row("mcp-server-executes", listOf("pay"), { brings(ToolOrigin.Mcp) }, { brings(ToolOrigin.External) }),
        Row("mcp-key-in-meta", listOf("pay"), { brings(ToolOrigin.Mcp) }, { brings(ToolOrigin.Mcp, writes = false) }),
        Row("mcp-effect-unseen", listOf("pay"), { brings(ToolOrigin.Mcp, writes = false) }, { brings(ToolOrigin.External) }),
        Row("mcp-content-dropped", listOf("pay"), { brings(ToolOrigin.Mcp) }, { pays() }),
        Row("external-retries", listOf("pay"), { brings(ToolOrigin.External) }, { brings(ToolOrigin.Mcp) }),
        Row("external-exceptions", listOf("pay"), { brings(ToolOrigin.External) }, { brings(ToolOrigin.External, writes = false) }),
        Row("external-answers", listOf("pay"), { brings(ToolOrigin.External) }, { pays() }),
        Row("external-cancellation", listOf("pay"), { brings(ToolOrigin.External, writes = false) }, { pays() }),
        Row("middleware-answers", listOf("wrapToolCall"), { reads(); answering()() }, { reads(); observing()() }),
        Row("middleware-outcome", listOf("wrapToolCall"), { reads(); answering()() }, { answering()() }),
        Row("middleware-effect", listOf("Auditing"), { reads(); middleware { use(Auditing()) } }, { reads(); observing()() }),
        Row("middleware-replaces-write", listOf("wrapToolCall"), { pays(); answering()() }, { reads(); answering()() }),
        Row(
            "delegated-work", listOf("stock"),
            { childAgent("stock", Shop().child(store), "Reserves") { _, _ -> ToolDecision.Allow }; kept() }, { kept(); pays() },
        ),
    )

    private class Auditing : AgentMiddleware<Customer>

    @Test
    fun `each row stands in the manifest of an agent that leaves it open, and not of one that does not`() {
        for (row in rows) {
            val shown = rows(agent(row.shown))
            assertContains(shown.keys, row.id)
            assertEquals(row.where, shown.getValue(row.id).texts("where"), row.id)
            assertFalse(row.id in rows(agent(row.absent)), "${row.id} stands where it does not hold")
        }
        assertEquals(openPoints.map { it.id }.toSet(), rows.map { it.id }.toSet() + "outside-the-agent", "a row without its two agents")
    }

    @Test
    fun `the calls that go around the agent are named for every agent`() {
        val only = rows(createAgent(FakeModel.scripted("x")) {})
        assertEquals(setOf("outside-the-agent"), only.keys)
        val row = only.getValue("outside-the-agent")
        assertEquals(emptyList(), row.texts("where"))
        for (path in listOf("Admitted.execute", "List<Tool>.asUnmanagedPort", "ChatModel.asUnmanagedPort", "ManagedTool.call", "Server.kaitTools")) {
            assertContains(row.text("says"), path)
        }
    }

    @Test
    fun `a tool that hands work to a child agent is no write of this agent, whose own rows stay`() {
        val parent = rows(agent { kept(); childAgent("stock", Shop().child(store), "Reserves") { _, _ -> ToolDecision.Allow } })
        assertEquals(setOf("delegated-work", "outside-the-agent"), parent.keys)
        assertContains(rows(Shop().child(store)).keys, "write-end-needs-a-person")
    }

    @Test
    fun `the rows come in one order, each a whole sentence of one class`() {
        val all = agent {
            kept(NoRecords(store))
            checkpointer = LastWins()
            reads()
            pays { asked(because = false) }
            answering()()
        }
        val shown = rows(all)
        assertEquals(openPoints.map { it.id }.filter { it in shown }, shown.keys.toList())
        for ((id, row) in shown) {
            assertEquals(listOf("id", "where", "class", "says", "faults"), row.keys.toList(), id)
            assertContains(setOf("takenOver", "weaker", "cannotBeVerified", "lost"), row.text("class"), id)
            assertTrue(row.text("says").first().isUpperCase() && row.text("says").endsWith("."), row.text("says"))
        }
        assertEquals(all.manifest(), all.manifest())
        assertEquals("notEstablished", all.manifest().keys.last())
    }
}
