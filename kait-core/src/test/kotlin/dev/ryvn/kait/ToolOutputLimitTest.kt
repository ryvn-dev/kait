@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolWrites
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Export(val of: String)

/** What the model gets of an output that is longer than the agent's limit, and where the rest is. */
class ToolOutputLimitTest {
    private val alice = Customer("alice")
    private val lines = (1..20_000).joinToString("\n") { "line $it" }

    private fun export(id: String, of: String = "orders"): ToolCall = ToolCall(id, "export_rows", buildJsonObject { put("of", of) })

    private fun agent(
        script: TurnScript,
        output: String = lines,
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        settings()
        tools { readTool<Export>("export_rows", "Exports rows") { output } }
    }

    private fun sent(request: ModelRequest): String = request.messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun `an agent that sets nothing sends its model the first 80000 characters and says so`() = runBlocking {
        assertTrue(lines.length > 160_000)
        val script = TurnScript(calls(export("c1")))

        val result = agent(script).invoke("Export", alice)

        val text = sent(script.requests.last())
        assertEquals(lines.take(80_000), text.take(80_000))
        val sentence = "\n\n[This output is not whole: the tool returned ${lines.length} characters and only the first 80000 are shown, so its end is missing."
        assertTrue(text.drop(80_000).startsWith(sentence), text.drop(80_000))
        val call = result.toolCalls.single()
        assertEquals(text, call.content?.text)
        assertEquals(lines.length, call.fullLength)
        assertEquals(lines, call.fullText)
        assertEquals(ToolCallOutcome.Completed, call.outcome)
    }

    @Test
    fun `an output as long as the limit is sent as it is`() = runBlocking {
        val script = TurnScript(calls(export("c1")))
        val output = "x".repeat(80_000)

        val call = agent(script, output).invoke("Export", alice).toolCalls.single()

        assertEquals(output, sent(script.requests.last()))
        assertNull(call.fullLength)
        assertNull(call.fullText)
    }

    @Test
    fun `an agent can set its own limit, or none`() = runBlocking {
        val narrow = TurnScript(calls(export("c1")))
        agent(narrow, settings = { maxToolOutputChars = 6 }).invoke("Export", alice)
        assertTrue(sent(narrow.requests.last()).startsWith("line 1\n\n[This output is not whole: the tool returned ${lines.length} characters"))

        val open = TurnScript(calls(export("c1")))
        agent(open, settings = { maxToolOutputChars = null }).invoke("Export", alice)
        assertEquals(lines, sent(open.requests.last()))
    }

    @Test
    fun `a cut never leaves half of a character`() = runBlocking {
        val script = TurnScript(calls(export("c1")))

        agent(script, "ab\uD83D\uDE00cd", settings = { maxToolOutputChars = 3 }).invoke("Export", alice)

        assertTrue(sent(script.requests.last()).startsWith("ab\n\n[This output is not whole: the tool returned 6 characters and only the first 2 are shown, so its end is missing."))
    }

    @Test
    fun `a limit the runtime cannot keep is refused when the agent is built`() {
        for (limit in listOf(0, -1, 1_048_577)) {
            val refused = assertFailsWith<KaitConfigurationException> { agent(TurnScript(), settings = { maxToolOutputChars = limit }) }
            assertEquals("KAIT-E216", refused.code)
            assertTrue("maxToolOutputChars" in refused.message!!, refused.message)
        }
        agent(TurnScript(), settings = { maxToolOutputChars = 1_048_576 })
    }

    @Test
    fun `middleware around a tool sees the whole output`() = runBlocking {
        val seen = mutableListOf<Int>()
        val script = TurnScript(calls(export("c1")))
        val agent = agent(script, settings = {
            middleware { wrapToolCall { request, handler -> handler(request).also { seen += it.text.length } } }
        })

        agent.invoke("Export", alice)

        assertEquals(listOf(lines.length), seen)
    }

    @Test
    fun `a failure text is cut like any other`() = runBlocking {
        val script = TurnScript(calls(export("c1")))
        val agent = createAgent<Customer> {
            model = script.model()
            maxToolOutputChars = 100
            tools { readTool<Export>("export_rows", "Exports rows") { throw ToolException("export_rows", "x".repeat(500)) } }
        }

        val call = agent.invoke("Export", alice).toolCalls.single()

        assertEquals(ToolCallOutcome.Failed, call.outcome)
        assertTrue("[This output is not whole: the tool returned " in sent(script.requests.last()))
    }

    @Test
    fun `the application's own code gets the whole output of a tool it calls`() = runBlocking {
        val text = agent(TurnScript()).runScope(alice) { tools.call(export("c1"), step = 0, index = 0).text }

        assertEquals(lines, text)
    }

    @Test
    fun `the events of a stream say what the model read`() = runBlocking {
        val script = TurnScript(calls(export("c1")))

        val finished = agent(script).stream("Export", alice).toList().filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(sent(script.requests.last()), finished.result)
    }

    @Test
    fun `the manifest says the limit, and says it when there is none`() {
        fun limits(limit: Int?) = agent(TurnScript(), settings = { maxToolOutputChars = limit }).manifest().getValue("limits").jsonObject

        assertEquals("80000", agent(TurnScript()).manifest().getValue("limits").jsonObject["maxToolOutputChars"].toString())
        assertEquals("500", limits(500)["maxToolOutputChars"].toString())
        assertEquals("null", limits(null)["maxToolOutputChars"].toString())
        assertTrue("""{"name":"maxToolOutputChars","scope":"call","max":500}""" in limits(500)["declared"].toString())
    }

    @Test
    fun `the step of a write keeps the whole output, and loading the turn does not bring it`() = runBlocking {
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val script = TurnScript(calls(note("c1", "one")))
        val agent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                writeTool<TurnNote>(
                    "add_note", "Notes something", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> note.text },
                ) { _, _, _ -> lines }
            }
        }

        assertIs<Turn.Completed>(agent.start("Note it", alice, "r1", owner = aliceOwner))

        val stored = store.loadRun("r1")!!
        val end = assertIs<StepRecord.Completed>(stored.steps.single())
        assertEquals(sent(script.requests.last()), end.result.jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(setOf("length", "sha256"), end.result.jsonObject.getValue("full").jsonObject.keys)
        assertEquals(lines, store.stepOutput("r1", end.step))
        val write = stored.toolWrites().single()
        assertEquals(lines.length, write.fullLength)
        assertNull(write.fullText)
        assertEquals(sent(script.requests.last()), write.content?.text)
    }
}
