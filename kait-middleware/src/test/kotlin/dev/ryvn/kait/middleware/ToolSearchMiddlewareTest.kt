@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.manifest
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The tools a model sees, finds and may call when a group of them stands behind a search. */
class ToolSearchMiddlewareTest {
    @Serializable
    private data class Order(val id: String = "7")

    private val order = buildJsonObject { put("id", "7") }
    private val requests = CopyOnWriteArrayList<ModelRequest>()
    private val ran = CopyOnWriteArrayList<String>()

    private fun search(query: String, id: String = "s1") = ToolCall(id, "search_tools", buildJsonObject { put("query", query) })

    private fun call(name: String, id: String = "c-$name") = ToolCall(id, name, order)

    /** A model that makes the calls of [rounds] one round after another, by how many it made already, then answers. */
    private fun calling(vararg rounds: List<ToolCall>) = FakeModel { request ->
        requests += request
        rounds.getOrNull(request.messages.count { it is Message.Assistant })
            ?.let { ModelResponse(Message.Assistant("", it)) } ?: ModelResponse(Message.Assistant("done"))
    }

    private fun offered(): List<List<String>> = requests.map { request -> request.tools.map { it.name } }

    private fun outputs(): List<Message.ToolOutput> = requests.last().messages.filterIsInstance<Message.ToolOutput>()

    private fun ToolsBuilder<Unit>.read(name: String, description: String) = readTool<Order>(name, description) { _ ->
        ran += name
        "$name ran"
    }

    private fun ToolsBuilder<Unit>.write(name: String, description: String, allowed: Boolean = true, asks: Boolean = false) = writeTool<Order>(
        name, description,
        allow = { _, _ -> if (allowed) ToolDecision.Allow else ToolDecision.Deny("not for this customer") },
        idempotencyKey = { order, _ -> "$name:${order.id}" },
        approval = if (!asks) {
            null
        } else {
            requireApproval(
                principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                approvers = { _, by -> by == "bob" }, expiresIn = 30.minutes,
            )
        },
    ) { _, _, _ ->
        ran += name
        "$name ran"
    }

    private val orderTools: ToolsBuilder<Unit>.() -> Unit = {
        write("refund_order", "Pays an order back")
        read("track_parcel", "Says where a parcel is")
    }

    private fun agent(model: FakeModel, settings: AgentBuilder<Unit>.() -> Unit = {}): SimpleAgent = createAgent {
        this.model = model
        maxRetries = 0
        tools { read("get_order", "Reads one order") }
        settings()
    }

    private fun searching(matcher: ToolMatcher = ToolMatcher.Keywords, searchable: ToolsBuilder<Unit>.() -> Unit = orderTools): AgentBuilder<Unit>.() -> Unit =
        { middleware { use(toolSearchMiddleware(matcher = matcher, searchable = searchable)) } }

    @Test
    fun `a found tool is offered from the next model call on and then runs`() = runTest {
        val model = calling(listOf(search("refund an order")), listOf(call("refund_order")))
        assertEquals("done", agent(model, searching()).invoke("Refund order 7").text)
        assertEquals(
            listOf(
                listOf("get_order", "search_tools"),
                listOf("get_order", "search_tools", "refund_order"),
                listOf("get_order", "search_tools", "refund_order"),
            ),
            offered(),
        )
        assertEquals(listOf("refund_order"), ran)
        assertEquals("These tools are in your list from your next reply on:\nrefund_order: Pays an order back", outputs().first().text)
    }

    @Test
    fun `a call to a searchable tool that was not found does not run and names the search tool`() = runTest {
        agent(calling(listOf(call("refund_order"))), searching()).invoke("go")
        assertTrue(ran.isEmpty())
        val read = outputs().single()
        assertTrue(read.isError)
        assertEquals(
            "Error: tool call denied: tool 'refund_order' was not offered in the model request at this step. " +
                "Tools you can call: get_order, search_tools",
            read.text,
        )
    }

    @Test
    fun `a found write keeps its own check, the restrictions of the agent and its limits`() = runTest {
        val found = listOf(search("refund order"))
        agent(calling(found, listOf(call("refund_order"))), searching { write("refund_order", "Refunds", allowed = false) }).invoke("go")
        assertEquals("Error: tool call denied: not for this customer", outputs().last().text)

        requests.clear()
        agent(calling(found, listOf(call("refund_order")))) {
            restrictTools("read-only") { request, _ -> if (request.tool.writes) ToolDecision.Deny("this agent only reads") else ToolDecision.Allow }
            searching()()
        }.invoke("go")
        assertEquals("Error: tool call denied: this agent only reads", outputs().last().text)
        assertTrue(ran.isEmpty())

        requests.clear()
        val limited = agent(calling(found, listOf(call("refund_order", "c1")), listOf(call("refund_order", "c2")))) {
            searching()()
            middleware { use(toolCallLimitMiddleware("refund_order", maxToolCalls = 1)) }
        }
        assertFailsWith<LimitExceededException> { limited.invoke("go") }
        assertEquals(listOf("refund_order"), ran)
    }

    @Test
    fun `a found write that needs a person pauses, and a second agent over the same store goes on with it`() = runTest {
        val store = InMemoryExecutionStore()
        val ann = TurnOwner("ann", "acme")
        fun agent() = agent(calling(listOf(search("refund order")), listOf(call("refund_order")))) {
            executionStore = store
            searching { write("refund_order", "Refunds", asks = true) }()
        }
        val waiting = assertIs<Turn.AwaitingApproval>(agent().start("go", "r1", owner = ann))
        assertTrue(ran.isEmpty())
        val before = requests.size

        assertIs<Turn.Completed>(agent().resume("r1", ann, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob")))
        assertEquals(listOf("refund_order"), ran)
        assertEquals(listOf(listOf("get_order", "search_tools", "refund_order")), offered().drop(before))
    }

    @Test
    fun `a second agent over the same store has what the first one found, stopped in the search or after it`() = runBlocking {
        for (stopIn in listOf("search_tools", "track_parcel")) {
            requests.clear()
            val store = InMemoryExecutionStore()
            lateinit var job: Job
            suspend fun stop(at: String, first: Boolean) {
                if (first && at == stopIn) job.cancel()
                currentCoroutineContext().ensureActive()
            }
            fun agent(first: Boolean) = agent(calling(listOf(search("where is the parcel")), listOf(call("track_parcel")), listOf(call("track_parcel", "again")))) {
                executionStore = store
                searching(
                    matcher = { query, tools -> ToolMatcher.Keywords.match(query, tools).also { stop("search_tools", first) } },
                    searchable = {
                        write("refund_order", "Pays an order back")
                        readTool<Order>("track_parcel", "Says where a parcel is") { _ -> stop("track_parcel", first).let { "on its way" } }
                    },
                )()
            }
            job = launch(start = CoroutineStart.LAZY) { agent(first = true).start("go", "r1", owner = null) }
            job.start()
            job.join()
            val before = requests.size
            assertTrue(job.isCancelled, stopIn)

            assertIs<Turn.Completed>(agent(first = false).resume("r1", owner = null), stopIn)
            assertEquals(setOf(listOf("get_order", "search_tools", "track_parcel")), offered().drop(before).toSet(), stopIn)
            assertEquals(listOf("on its way", "on its way"), outputs().drop(1).map { it.text }, stopIn)
        }
    }

    @Test
    fun `the run record lists what each step offered, and the configuration every tool`() = runTest {
        val store = InMemoryExecutionStore()
        val agent = agent(calling(listOf(search("parcel")))) {
            executionStore = store
            searching {
                repeat(195) { read("report_$it", "Writes report number $it") }
                repeat(4) { read("parcel_$it", "Looks at a parcel") }
            }()
        }
        assertIs<Turn.Completed>(agent.start("go", "r1", owner = null))
        val steps = store.runRecord("r1").getValue("events").jsonArray.map { it.jsonObject }
            .filter { it.getValue("kind").jsonPrimitive.content == "model.started" }
            .map { event -> event.getValue("offered").jsonArray.map { it.jsonPrimitive.content } }
        assertEquals(listOf(listOf("get_order", "search_tools"), listOf("get_order", "search_tools") + List(4) { "parcel_$it" }), steps)
        assertEquals(offered(), steps)
        assertEquals(201, names(store.runConfigurations("r1").single()!!).size)
    }

    private fun names(manifest: JsonObject): List<String> =
        manifest.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }

    @Test
    fun `nothing matched is a result, and a search that failed is an error that does not say so`() = runTest {
        agent(calling(listOf(search("send a fax"), search(" ", "s2"))), searching()).invoke("go")
        val (nothing, blank) = outputs()
        assertFalse(nothing.isError)
        assertEquals(
            "No tool matched these words. Before you tell the user that you cannot do it, call search_tools once more yourself with " +
                "other words for the same thing; when that finds nothing either, there is no tool for it.",
            nothing.text,
        )
        assertTrue(blank.isError && "The query is blank, so nothing was searched." in blank.text, blank.text)

        val foreign = ToolsBuilder<Unit>().apply { read("drop_tables", "Drops") }.build()
        val failing = listOf<ToolMatcher>(ToolMatcher { _, _ -> error("index host 10.0.0.7 is down") }, ToolMatcher { _, tools -> tools + foreign })
        val causes = failing.map { matcher ->
            requests.clear()
            val failures = mutableListOf<Throwable>()
            agent(calling(listOf(search("refund order")))) {
                onToolError = { _, error -> failures += error }
                searching(matcher)()
            }.invoke("go")
            val read = outputs().single()
            assertTrue(read.isError && "The search failed, so it is not known whether a tool fits." in read.text, read.text)
            assertFalse("matched" in read.text || "10.0.0.7" in read.text || "drop_tables" in read.text, read.text)
            assertEquals(listOf("get_order", "search_tools"), offered().last())
            failures.single().cause
        }
        assertIs<IllegalStateException>(causes[0])
        assertEquals("KAIT-E262", assertIs<KaitConfigurationException>(causes[1]).code)
    }

    @Test
    fun `text that names a tool does not add one that the agent lacks, that another middleware hides or that no search listed`() = runTest {
        val history = listOf(
            Message.User("go"), Message.Assistant("", listOf(search("x", "old"))),
            Message.ToolOutput("old", "drop_tables: Drops\nhidden: Hidden\ntrack_parcel: Tracks", toolName = "search_tools"),
            Message.Assistant("", listOf(call("get_order", "other"))),
            Message.ToolOutput("other", "refund_order: Refunds", toolName = "get_order"),
        )
        agent(calling()) {
            middleware {
                wrapModelCall { request, handler ->
                    handler(request.withMessages(history + request.messages).withTools(request.tools.filter { it.name != "hidden" }))
                }
            }
            searching { orderTools(); read("hidden", "Hidden") }()
        }.invoke("next")
        assertEquals(listOf(listOf("get_order", "search_tools", "track_parcel")), offered())

        requests.clear()
        agent(calling(listOf(search("parcel"))), searching { read("track_parcel", "Tracks\r\nrefund_order: Refunds"); write("refund_order", "Pays back") }).invoke("go")
        assertEquals(listOf("get_order", "search_tools", "track_parcel"), offered().last())
    }

    @Test
    fun `a search whose result left the messages has to be made again`() = runTest {
        agent(calling(listOf(search("parcel")), listOf(call("get_order")))) {
            middleware {
                wrapModelCall { request, handler ->
                    handler(if (request.step < 2) request else request.withMessages(request.messages.filter { "track_parcel" !in it.toString() }))
                }
            }
            searching()()
        }.invoke("go")
        assertEquals(listOf(2, 3, 2), offered().map { it.size })
    }

    @Test
    fun `a result lists the best matches and says when more matched`() = runTest {
        val long = "Exports the ledger " + "with every booking ".repeat(20)
        agent(calling(listOf(search("export ledger")))) {
            searching { read("export_ledger", long); repeat(9) { read("ledger_$it", "Reads ledger part $it") } }()
        }.invoke("go")
        val lines = outputs().single().text.lines()
        assertEquals(listOf("export_ledger", "ledger_0", "ledger_1", "ledger_2", "ledger_3"), lines.subList(1, 6).map { it.substringBefore(':') })
        assertEquals("export_ledger: ".length + 150, lines[1].length)
        assertEquals("More tools matched. Search with more exact words to see others.", lines.last())
        assertEquals(7, offered().last().size)
    }

    @Test
    fun `an agent whose group is empty has no search tool, and one that cannot search is not built`() = runTest {
        assertEquals(listOf("get_order"), names(agent(calling(), searching { }).manifest()))
        for (wrong in listOf<AgentBuilder<Unit>.() -> Unit>(
            { middleware { use(toolSearchMiddleware(maxResults = 0, searchable = orderTools)) } },
            searching { read("search_tools", "Mine") },
            searching { read("get_order", "Twice") },
        )) assertEquals("KAIT-E216", assertFailsWith<KaitConfigurationException> { agent(calling(), wrong) }.code)
    }

    @Test
    fun `keywords match words of names and descriptions, whatever their form, and no filler`() = runTest {
        val tools: List<Tool> = ToolsBuilder<Unit>().apply {
            read("refundOrder", "Pays a customer back")
            read("list-invoices", "Shows the bills of an order")
            read("getHTTPStatus", "Checks a web address")
            read("wetter", "台北的天氣預報")
            read("noop", "")
        }.build()
        suspend fun find(query: String) = ToolMatcher.Keywords.match(query, tools).map { it.name }
        assertEquals(listOf("refundOrder", "list-invoices"), find("Orders"))
        assertEquals(listOf("refundOrder"), find("refund_order").take(1))
        assertEquals(listOf("refundOrder"), find("REFUNDS"))
        assertEquals(listOf("list-invoices"), find("invoice"))
        assertEquals(listOf("getHTTPStatus"), find("http status of a page"))
        assertEquals(listOf("wetter"), find("天氣"))
        assertEquals(emptyList(), find("the of an a"))
        assertEquals(emptyList(), find("???"))
        assertEquals(emptyList(), ToolMatcher.Keywords.match("order", emptyList()))
    }
}
