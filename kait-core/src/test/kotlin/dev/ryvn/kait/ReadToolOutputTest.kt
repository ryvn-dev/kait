@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Dump(val of: String, val offset: Int = 0)

/** The tool a run offers its model once an output was cut, by which the model reads on in it. */
class ReadToolOutputTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val lines = (1..200).joinToString("\n") { "line $it" }
    private val requests = CopyOnWriteArrayList<ModelRequest>()

    private fun dump(id: String, of: String = "orders"): ToolCall = ToolCall(id, "dump", buildJsonObject { put("of", of) })

    private fun readOn(id: String, output: String, from: Int): ToolCall =
        ToolCall(id, "read_tool_output", buildJsonObject { put("output", output); put("from", from) })

    private fun outputs(request: ModelRequest): List<String> = request.messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    /** The call that the sentence at the end of [text] tells the model to make, or null. */
    private fun followed(text: String, id: String): ToolCall? =
        Regex("""(?:To read on|Before you answer), call '([a-z_]+)' with (\{.*})(?: to read on)?\.]$""").find(text)?.let { match ->
            ToolCall(id, match.groupValues[1], Json.parseToJsonElement(match.groupValues[2]).jsonObject)
        }

    /** A model that asks for [first], then makes every call its last tool output tells it to, then answers. */
    private fun following(first: ModelResponse): FakeModel = FakeModel { request ->
        requests += request
        val read = outputs(request)
        if (read.isEmpty()) return@FakeModel first
        followed(read.last(), "r${read.size}")?.let { calls(it) } ?: ModelResponse(Message.Assistant("done"))
    }

    private fun agent(
        model: ChatModel,
        store: ExecutionStore? = null,
        settings: AgentBuilder<Customer>.() -> Unit = {},
        content: (Dump) -> ToolContent = { ToolContent(lines) },
    ): Agent<Customer> = createAgent<Customer> {
        this.model = model
        executionStore = store
        maxToolOutputChars = 500
        maxSteps = 20
        settings()
        tools {
            readTool<Dump, ToolContent>("dump", "Dumps rows") { content(it) }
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

    /** The pages of [read], each without the sentence after it, put together. */
    private fun together(read: List<String>): String = read.joinToString("") { it.replace(Regex("""\n\n\[[^\[]*]$"""), "") }

    @Test
    fun `a model that follows the sentence reads the whole output`() = runBlocking {
        val result = agent(following(calls(dump("c1")))).invoke("Dump", alice)

        val read = outputs(requests.last())
        assertTrue(read.size > 3)
        assertEquals(lines, together(read))
        assertEquals("[This output is not whole: the tool returned ${lines.length} characters and only the first 500 are shown, so its end " +
            "is missing. Before you answer, call 'read_tool_output' with {\"output\":\"tool-call:0:0\",\"from\":500} to read on.]", read.first().substringAfter("\n\n"))
        assertTrue(read[1].endsWith("\n\n[There is more. To read on, call 'read_tool_output' with {\"output\":\"tool-call:0:0\",\"from\":1000}.]"))
        assertEquals(listOf("dump") + List(read.size - 1) { "read_tool_output" }, result.toolCalls.map { it.toolName })
        assertTrue(result.toolCalls.all { it.outcome == ToolCallOutcome.Completed && !it.writes })
        assertEquals(500, result.toolCalls.first().content?.next?.arguments?.get("from").toString().toInt())
        assertNull(result.toolCalls[1].fullLength, "a page is no cut output")
    }

    @Test
    fun `the reading tool is offered only once an output was cut`() = runBlocking {
        agent(following(calls(dump("c1")))).invoke("Dump", alice)
        assertEquals(listOf("dump"), requests.first().tools.map { it.name })
        assertTrue(requests.drop(1).all { request -> request.tools.map { it.name } == listOf("dump", "read_tool_output") })

        requests.clear()
        val script = TurnScript(calls(dump("c1")), calls(readOn("c2", "tool-call:0:0", 0)))
        val result = agent(script.model()) { ToolContent("short") }.invoke("Dump", alice)
        assertTrue(script.requests.all { request -> request.tools.map { it.name } == listOf("dump") })
        assertEquals(ToolCallOutcome.Rejected, result.toolCalls.last().outcome)
        assertTrue("read_tool_output" in outputs(script.requests.last()).last() && "dump" in outputs(script.requests.last()).last())
    }

    @Test
    fun `after the last page the tool's own way on is there`() = runBlocking {
        val model = following(calls(dump("c1")))
        val result = agent(model) { dump ->
            if (dump.offset == 0) ToolContent(lines).withNext("dump", dump.copy(offset = 200)) else ToolContent("the rest")
        }.invoke("Dump", alice)

        val read = outputs(requests.last())
        assertEquals("the rest", read.last())
        assertEquals("dump", result.toolCalls.last().toolName)
        assertTrue(read[read.size - 2].endsWith("[There is more. To read on, call 'dump' with {\"of\":\"orders\",\"offset\":200}.]"))
    }

    @Test
    fun `a resumed turn reads on from its store, and loads the text only when it is asked for`() = runBlocking {
        val asked = CopyOnWriteArrayList<StepKey>()
        val counting = object : ExecutionStore by store {
            override suspend fun stepOutput(runId: String, step: StepKey): String? = store.stepOutput(runId, step).also { asked += step }
        }
        val script = TurnScript(calls(dump("c1")), calls(book("c2")), calls(readOn("c3", "tool-call:0:0", 500)))
        val waiting = assertIs<Turn.AwaitingApproval>(agent(script.model(), counting).start("Dump", alice, "r1", owner = aliceOwner))
        assertEquals(emptyList(), asked.toList())

        val done = assertIs<Turn.Completed>(
            agent(script.model(), counting)
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob")),
        ).result

        assertTrue(outputs(script.requests.last()).last().startsWith(lines.substring(500, 1000)))
        assertEquals(listOf(StepKey("tool-call:0:0", 0)), asked.toList())
        assertEquals(listOf("tool-call:0:0", "tool-call:1:0"), store.loadRun("r1")!!.steps.map { it.step.id }, "a page got a step")
        assertEquals(ToolCallOutcome.Completed, done.toolCalls.last().outcome)
    }

    @Test
    fun `a store that does not forward the kept output costs the page and not the turn`() = runBlocking {
        val wrapper = object : ExecutionStore by store {
            override suspend fun stepOutput(runId: String, step: StepKey): String? = super<ExecutionStore>.stepOutput(runId, step)
        }
        val script = TurnScript(calls(dump("c1")), calls(book("c2")), calls(readOn("c3", "tool-call:0:0", 500)))
        val waiting = assertIs<Turn.AwaitingApproval>(agent(script.model(), wrapper).start("Dump", alice, "r1", owner = aliceOwner))
        CapturedLogs.clear()

        val done = agent(script.model(), wrapper)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob"))

        assertIs<Turn.Completed>(done)
        assertTrue(outputs(script.requests.last()).last().startsWith("No more of output 'tool-call:0:0' is kept"))
        val warning = CapturedLogs.from("dev.ryvn.kait.core.ToolCalls").single { it.level == Level.WARN }
        assertEquals("KAIT-E251", warning.keyValues["code"])
    }

    @Test
    fun `a page read in the step that pauses for a person is there after the resume`() = runBlocking {
        val script = TurnScript(calls(dump("c1")), calls(book("c2"), readOn("c3", "tool-call:0:0", 500)))
        val waiting = assertIs<Turn.AwaitingApproval>(agent(script.model(), store).start("Dump", alice, "r1", owner = aliceOwner))

        val done = agent(script.model(), store)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob"))

        assertIs<Turn.Completed>(done)
        assertTrue(outputs(script.requests.last()).last().startsWith(lines.substring(500, 1000)))
    }

    @Test
    fun `an output that is not there, or a place outside it, is answered in words`() = runBlocking {
        val script = TurnScript(calls(dump("c1")), calls(readOn("c2", "tool-call:7:7", 0)), calls(readOn("c3", "tool-call:0:0", 99_999)), calls(readOn("c4", "tool-call:0:0", -1)))

        agent(script.model(), settings = { throwOnToolError = true }).invoke("Dump", alice)

        val (_, unknown, beyond, before) = outputs(script.requests.last())
        assertEquals("Nothing was read: this turn has no cut output 'tool-call:7:7'. Call read_tool_output again with output set to one of: tool-call:0:0.", unknown)
        assertEquals("Output 'tool-call:0:0' has ${lines.length} characters, so there is nothing at 99999. Pass a from between 0 and ${lines.length - 1}.", beyond)
        assertEquals("Output 'tool-call:0:0' has ${lines.length} characters, so there is nothing at -1. Pass a from between 0 and ${lines.length - 1}.", before)
    }

    @Test
    fun `of an output that is longer than what is kept, the last page says so`() = runBlocking {
        val long = "x".repeat(1_048_576 + 10)
        val script = TurnScript(calls(dump("c1")), calls(readOn("c2", "tool-call:0:0", 1_048_570)))
        val result = agent(script.model(), store) { ToolContent(long).withNext("dump", Dump("more", 5)) }.start("Dump", alice, "r1", owner = aliceOwner)

        assertEquals(
            "xxxxxx\n\n[Cut: the tool returned 1048586 characters and only the first 1048576 are kept. For the rest, call 'dump' again with a narrower request.]",
            outputs(script.requests.last()).last(),
        )
        val call = assertIs<Turn.Completed>(result).result.toolCalls.first()
        assertEquals(1_048_586, call.fullLength)
        assertEquals(1_048_576, call.fullText?.length)
    }

    @Test
    fun `an output whose rest only the memory of an earlier process had is answered in words`() = runBlocking {
        val script = TurnScript(calls(dump("c1"), dump("c0")), calls(book("c2")), calls(readOn("c3", "tool-call:0:0", 500)))
        val caching: AgentBuilder<Customer>.() -> Unit = {
            middleware { wrapToolCall { request, handler -> if (request.call.id == "c1") ToolResult("c1", lines) else handler(request) } }
        }
        val waiting = assertIs<Turn.AwaitingApproval>(agent(script.model(), store, caching).start("Dump", alice, "r1", owner = aliceOwner))

        agent(script.model(), store, caching)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob"))

        assertEquals(
            "No more of output 'tool-call:0:0' is kept: it was sent whole, or its rest is gone. For more, call 'dump' again with a narrower request.",
            outputs(script.requests.last()).last(),
        )
    }

    @Test
    fun `an application's own tool of that name is the one that is called`() = runBlocking {
        val script = TurnScript(calls(dump("c1")), calls(ToolCall("c2", "read_tool_output", JsonObject(emptyMap()))))
        val agent = createAgent<Customer> {
            model = script.model()
            maxToolOutputChars = 500
            tools {
                readTool("read_tool_output", "The application's own") { "mine" }
                readTool<Dump>("dump", "Dumps rows") { lines }
            }
        }

        agent.invoke("Dump", alice)

        val (cut, own) = outputs(script.requests.last())
        assertEquals("[Cut: the tool returned ${lines.length} characters and only the first 500 are shown.]", cut.substringAfter("\n\n"))
        assertEquals("mine", own)
        assertEquals(listOf("read_tool_output", "dump"), script.requests.last().tools.map { it.name })
    }

    @Test
    fun `pages of one character still get to the end`() = runBlocking {
        val smiles = "\uD83D\uDE00\uD83D\uDE01\uD83D\uDE02"

        agent(following(calls(dump("c1"))), settings = { maxToolOutputChars = 1 }) { ToolContent(smiles) }.invoke("Dump", alice)

        val read = outputs(requests.last())
        assertTrue(read.first().startsWith("[This output is not whole: the tool returned 6 characters and only the first 0 are shown, so its end is missing."))
        assertEquals(smiles, together(read.drop(1)))
    }

    /** Sends the model only the tools that [kept] accepts for the request. */
    private fun narrowing(kept: (ModelRequest, ToolSpec) -> Boolean): AgentBuilder<Customer>.() -> Unit = {
        middleware { wrapModelCall { request, send -> send(request.withTools(request.tools.filter { kept(request, it) })) } }
    }

    @Test
    fun `a middleware that narrows the tools by name leaves the tool that a cut output names`() = runBlocking {
        val byName = narrowing { _, tool -> tool.name == "dump" }
        val result = agent(following(calls(dump("c1"))), settings = byName).invoke("Dump", alice)

        assertEquals(lines, together(outputs(requests.last())))
        assertEquals(listOf("dump"), requests.first().tools.map { it.name })
        assertTrue(requests.drop(1).all { request -> request.tools.map { it.name } == listOf("dump", "read_tool_output") })
        assertTrue(result.toolCalls.all { it.outcome == ToolCallOutcome.Completed })

        requests.clear()
        assertIs<Turn.Completed>(agent(following(calls(dump("c1"))), store, byName).start("Dump", alice, "r1", owner = aliceOwner))
        assertEquals(lines, together(outputs(requests.last())))
    }

    @Test
    fun `a middleware that takes every tool away takes the reading tool too`() = runBlocking {
        val script = TurnScript(calls(dump("c1")), calls(readOn("c2", "tool-call:0:0", 500)))
        val answerNow = narrowing { request, _ -> request.messages.none { it is Message.ToolOutput } }
        val result = agent(script.model(), settings = answerNow).invoke("Dump", alice)

        assertTrue(script.requests.size == 3 && script.requests.drop(1).all { it.tools.isEmpty() })
        assertEquals(ToolCallOutcome.Rejected, result.toolCalls.last().outcome)
    }

    @Test
    fun `restrictions and call limits hold for the reading tool like for any other`() = runBlocking {
        val denied = TurnScript(calls(dump("c1")), calls(readOn("c2", "tool-call:0:0", 500)))
        agent(denied.model(), settings = {
            restrictTools("own-tools") { request, _ -> if (request.call.name == "dump") ToolDecision.Allow else ToolDecision.Deny("only dump") }
        }).invoke("Dump", alice)
        assertTrue("only dump" in outputs(denied.requests.last()).last())

        val capped = agent(following(calls(dump("c1"))), settings = { middleware { use(toolCallLimitMiddleware("read_tool_output", 1)) } })
        val stopped = assertFailsWith<LimitExceededException> { capped.invoke("Dump", alice) }
        assertEquals(listOf("dump", "read_tool_output"), stopped.toolCalls.map { it.toolName }.take(2))
    }
}
