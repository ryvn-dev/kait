@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolWrites
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Search(val query: String, val offset: Int = 0)

@Serializable
private data class Source(val title: String, val page: Int)

/** What a run does with the content a tool returns: what the model gets of it, what the application gets, and what a turn keeps. */
class ToolContentRunTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val image = UnknownContentPart("image", buildJsonObject { put("id", "scan-1") })
    private val sources = listOf(Source("Lease 12", 3), Source("Lease 14", 9))
    private val searched = CopyOnWriteArrayList<Search>()

    private fun searchFor(id: String, query: String = "leases"): ToolCall =
        ToolCall(id, "search_contracts", buildJsonObject { put("query", query) })

    /** An agent whose search answers with [content], and whose booking waits for a person. */
    private fun agent(
        script: TurnScript,
        store: ExecutionStore?,
        settings: AgentBuilder<Customer>.() -> Unit = {},
        content: (Search) -> ToolContent,
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        settings()
        tools {
            readTool<Search, ToolContent>("search_contracts", "Searches the contracts") { search ->
                searched += search
                content(search)
            }
            if (store != null) {
                writeTool<BookingRequest>(
                    "create_booking", "Books a hotel",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, _ -> "book:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, _ -> true }, expiresIn = 30.minutes,
                    ),
                ) { request, _, _ -> "booked ${request.hotel}" }
            }
        }
    }

    private fun outputs(request: ModelRequest): List<Message.ToolOutput> = request.messages.filterIsInstance<Message.ToolOutput>()

    @Test
    fun `parts reach the model beside the text, and artifacts reach the application alone`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1")))
        val agent = agent(script, null) { ToolContent("Two leases.").withParts(listOf(image)).withArtifact("sources", sources) }

        val result = agent.invoke("Which leases?", alice)

        val sent = outputs(script.requests.last()).single()
        assertEquals("Two leases.", sent.text)
        assertEquals(listOf<ContentPart>(image), sent.parts)
        assertFalse("Lease 12" in script.requests.last().toString(), "the model was sent an artifact")
        assertEquals(sources, result.toolCalls.flatMap { it.content?.artifact<List<Source>>("sources").orEmpty() })
        assertEquals("Two leases.", result.toolCalls.single().content?.text)
    }

    @Test
    fun `where a tool says it goes on is one sentence after the text, for the model and in the content`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1")))
        val agent = agent(script, null) { search -> ToolContent("Lease 12").withNext("search_contracts", search.copy(offset = 1)) }

        val result = agent.invoke("Which leases?", alice)

        val expected = "Lease 12\n\n[This result is not whole: more follows. Before you answer, call 'search_contracts' yourself with {\"query\":\"leases\",\"offset\":1} to read on.]"
        assertEquals(expected, outputs(script.requests.last()).single().text)
        val content = result.toolCalls.single().content!!
        assertEquals(expected, content.text)
        assertEquals("search_contracts", content.next?.toolName)
    }

    @Test
    fun `a call that failed has the text the model read, and one that was refused has the refusal`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1"), ToolCall("c2", "fly", JsonObject(emptyMap()))))
        val agent = agent(script, null) { throw ToolException("search_contracts", "the index is closed") }

        val result = agent.invoke("Which leases?", alice)

        assertEquals(outputs(script.requests.last()).map { it.text }, result.toolCalls.map { it.content?.text })
        assertTrue(result.toolCalls.all { it.content!!.text.isNotBlank() })
    }

    @Test
    fun `a paused turn keeps the parts of a result and where it goes on, and a resume sends them on`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1"), book("c2")))
        fun agent() = agent(script, store) { search ->
            ToolContent("Lease 12").withParts(listOf(image)).withNext("search_contracts", search.copy(offset = 1))
        }
        val paused = assertIs<Turn.AwaitingApproval>(agent().start("Book it", alice, "r1", owner = aliceOwner))

        val kept = store.loadRun("r1")!!.run.state.jsonObject.getValue("results").jsonObject.getValue("0").jsonObject
        assertEquals("""[{"type":"image","payload":{"id":"scan-1"}}]""", kept["parts"].toString())
        assertEquals("""{"tool":"search_contracts","arguments":{"query":"leases","offset":1}}""", kept["next"].toString())
        val done = assertIs<Turn.Completed>(
            agent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob")),
        ).result

        assertEquals(1, searched.size)
        assertEquals(listOf<ContentPart>(image), outputs(script.requests.last()).first().parts)
        val search = done.toolCalls.first().content!!
        assertEquals(outputs(script.requests.last()).first().text, search.text)
        assertEquals(listOf<ContentPart>(image), search.parts)
        assertEquals(NextToolCall("search_contracts", buildJsonObject { put("query", "leases"); put("offset", 1) }), search.next)
        assertEquals("booked hotel-1", done.toolCalls.last().content?.text)
    }

    @Test
    fun `a result without parts or more to read adds nothing to a paused turn`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1"), book("c2")))
        agent(script, store) { ToolContent("Lease 12") }.start("Book it", alice, "r1", owner = aliceOwner)

        val kept = store.loadRun("r1")!!.run.state.jsonObject.getValue("results").jsonObject.getValue("0").jsonObject

        assertEquals(setOf("text", "isError", "outcome"), kept.keys)
    }

    @Test
    fun `calls that ended in an earlier step of a paused turn still say what they returned`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1")), calls(searchFor("c2", "deeds")), calls(book("c3")))
        fun agent() = agent(script, store) { ToolContent("about ${it.query}").withParts(listOf(image)) }
        val paused = assertIs<Turn.AwaitingApproval>(agent().start("Book it", alice, "r1", owner = aliceOwner))

        val done = assertIs<Turn.Completed>(
            agent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob")),
        ).result

        assertEquals(listOf("about leases", "about deeds", "booked hotel-1"), done.toolCalls.map { it.content?.text })
        assertEquals(listOf<ContentPart>(image), done.toolCalls.first().content?.parts)
    }

    @Test
    fun `two calls of one id in a paused turn do not get each other's content`() = runBlocking {
        val script = TurnScript(calls(searchFor("c1")), calls(searchFor("c1", "deeds")), calls(book("c3")))
        fun agent() = agent(script, store) { ToolContent("about ${it.query}") }
        val paused = assertIs<Turn.AwaitingApproval>(agent().start("Book it", alice, "r1", owner = aliceOwner))

        val done = assertIs<Turn.Completed>(
            agent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "bob")),
        ).result

        assertNull(done.toolCalls[0].content)
        assertNull(done.toolCalls[1].content)
        assertEquals("booked hotel-1", done.toolCalls[2].content?.text)
    }

    @Test
    fun `a write a store kept says what it returned, its parts and artifacts included`() = runBlocking {
        val agent = createAgent<Customer> {
            model = TurnScript(calls(note("c1", "one"))).model()
            executionStore = store
            tools {
                writeTool<TurnNote, ToolContent>(
                    "add_note", "Notes something", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> note.text },
                ) { _, _, _ -> ToolContent("noted").withParts(listOf(image)).withArtifact("row", 7) }
            }
        }

        assertIs<Turn.Completed>(agent.start("Note it", alice, "r1", owner = aliceOwner))

        val end = assertIs<StepRecord.Completed>(store.loadRun("r1")!!.steps.single()).result.jsonObject
        assertEquals(setOf("v", "outcome", "text", "parts", "artifacts"), end.keys)
        assertEquals("""[{"name":"row","value":7}]""", end["artifacts"].toString())
        assertEquals(JsonPrimitive("noted"), end["text"])
        val write = store.loadRun("r1")!!.toolWrites().single()
        assertEquals("noted", write.content?.text)
        assertEquals(7, write.content?.artifact<Int>("row"))
        assertEquals(listOf<ContentPart>(image), write.content?.parts)
    }
}
