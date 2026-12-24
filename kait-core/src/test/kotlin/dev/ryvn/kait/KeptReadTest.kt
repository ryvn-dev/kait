@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.core.toolWrites
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Report(val of: String)

@Serializable
private data class Payment(val order: String, val amount: Int)

/** The step of a read whose message alone would lose some of what it returned, and who reads that step. */
class KeptReadTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val lines = (1..200).joinToString("\n") { "line $it" }
    private val ran = CopyOnWriteArrayList<String>()
    private val first = StepKey("tool-call:0:0", 0)

    private fun report(id: String, of: String = "orders"): ToolCall = ToolCall(id, "read_report", buildJsonObject { put("of", of) })

    private fun pay(id: String, amount: Int): ToolCall =
        ToolCall(id, "pay", buildJsonObject { put("order", id); put("amount", amount) })

    private fun agent(
        script: TurnScript,
        store: ExecutionStore = this.store,
        settings: AgentBuilder<Customer>.() -> Unit = {},
        content: (Report) -> ToolContent = { ToolContent(lines) },
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        maxToolOutputChars = 100
        maxRetries = 0
        settings()
        tools {
            readTool<Report, ToolContent>("read_report", "Reads a report") { report ->
                ran += report.of
                content(report)
            }
            writeTool<Payment>(
                "pay", "Pays an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { payment, _ -> "pay:${payment.order}" },
                approval = requireApproval(
                    principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 30.minutes,
                    because = { payment, earlier -> "${(earlier + payment).sumOf { it.amount }} in total" },
                    onlyWhen = { payment, _, earlier -> (earlier + payment).sumOf { it.amount } > 100 },
                ),
            ) { payment, _, _ -> "paid ${payment.amount}" }
        }
    }

    private suspend fun start(agent: Agent<Customer>): Turn = agent.start("Report", alice, "r1", owner = aliceOwner)

    private suspend fun steps(): List<StepRecord> = store.loadRun("r1")!!.steps

    private fun sent(request: ModelRequest): List<String> = request.messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    @Test
    fun `a read whose output was cut leaves its end in a step that has no start`() = runBlocking {
        val script = TurnScript(calls(report("c1")))

        assertIs<Turn.Completed>(start(agent(script)))

        val step = assertIs<StepRecord.Completed>(steps().single())
        assertEquals(first, step.step)
        assertNull(step.intent)
        val end = step.result.jsonObject
        assertEquals(listOf("v", "outcome", "text", "tool", "next", "full"), end.keys.toList())
        assertEquals(sent(script.requests.last()).single(), end.getValue("text").jsonPrimitive.content)
        assertEquals("read_report", end.getValue("tool").jsonPrimitive.content)
        assertEquals(lines, store.stepOutput("r1", first))
    }

    @Test
    fun `a read with artifacts leaves a step, and one that its message holds whole leaves none`() = runBlocking {
        val part = UnknownContentPart("image", buildJsonObject { put("id", "scan-1") })
        val script = TurnScript(calls(report("c1", "sources"), report("c2", "scan"), report("c3", "short")))
        val agent = agent(script) { report ->
            when (report.of) {
                "sources" -> ToolContent("two").withArtifact("pages", listOf(3, 9))
                "scan" -> ToolContent("one").withParts(listOf(part)).withNext("read_report", Report("next"))
                else -> ToolContent("short")
            }
        }

        assertIs<Turn.Completed>(start(agent))

        val step = assertIs<StepRecord.Completed>(steps().single())
        assertEquals(first, step.step)
        assertEquals("""[{"name":"pages","value":[3,9]}]""", step.result.jsonObject["artifacts"].toString())
    }

    @Test
    fun `a read that failed with a long text leaves a failed step`() = runBlocking {
        val script = TurnScript(calls(report("c1")))

        assertIs<Turn.Completed>(start(agent(script) { throw ToolException("read_report", lines) }))

        val step = assertIs<StepRecord.Failed>(steps().single())
        assertEquals("failed", step.error.jsonObject.getValue("outcome").jsonPrimitive.content)
        assertTrue(lines in store.stepOutput("r1", first)!!)
    }

    @Test
    fun `a kept read is no write of the run, for its list and for its record`() = runBlocking {
        val script = TurnScript(calls(report("c1"), pay("c2", 10)))

        assertIs<Turn.Completed>(start(agent(script)))

        assertEquals(listOf("pay"), store.loadRun("r1")!!.toolWrites().map { it.toolName })
        val ends = store.runRecord("r1").getValue("events").jsonArray.map { it.jsonObject }
            .filter { it.getValue("kind").jsonPrimitive.content == "step.completed" }
        assertEquals(listOf("false", "true"), ends.map { it.getValue("write").toString() })
    }

    @Test
    fun `a kept read does not change what an approval rule counts`() = runBlocking {
        val script = TurnScript(calls(report("c1"), pay("c2", 60)), calls(report("c3")), calls(pay("c4", 30)), calls(pay("c5", 20)))

        val waiting = assertIs<Turn.AwaitingApproval>(start(agent(script))).approvals.single()

        assertEquals("c5", waiting.toolCallId)
        assertEquals("110 in total", waiting.because)
    }

    @Test
    fun `a resumed turn reads a kept read from its step and does not run it again`() = runBlocking {
        val script = TurnScript(calls(report("c1"), report("c2", "short")))
        val dying = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
                store.completeStep(runId, step, result, expectedVersion)
                throw IOException("the process died")
            }
        }
        val content: (Report) -> ToolContent = { report ->
            if (report.of == "short") ToolContent("short") else ToolContent(lines).withArtifact("rows", 200)
        }
        assertFailsWith<Exception> { start(agent(script, dying, content = content)) }
        assertEquals(1, ran.count { it == "orders" })

        val done = assertIs<Turn.Completed>(agent(script, content = content).resume("r1", alice, aliceOwner)).result

        assertEquals(1, ran.count { it == "orders" }, "a read whose end was kept ran again")
        val (kept, short) = done.toolCalls
        assertEquals(sent(script.requests.last()).first(), kept.content?.text)
        assertTrue(kept.handlerCalled)
        assertEquals(ToolCallOutcome.Completed, kept.outcome)
        assertEquals(lines.length, kept.fullLength)
        assertNull(kept.fullText, "a resume loaded the whole text")
        assertEquals(200, kept.content?.artifact<Int>("rows"))
        assertEquals("short", short.content?.text)
        assertFalse(kept.writes)
        assertTrue(done.allToolCallsRecorded)
    }

    @Test
    fun `a turn that paused after a kept read still has its artifacts and length`() = runBlocking {
        val script = TurnScript(calls(report("c1")), calls(pay("c2", 500)))
        fun agent() = agent(script) { ToolContent(lines).withArtifact("rows", 200) }
        val waiting = assertIs<Turn.AwaitingApproval>(start(agent())).approvals.single()

        val done = assertIs<Turn.Completed>(
            agent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvalId, by = "bob")),
        ).result

        val kept = done.toolCalls.first()
        assertEquals(200, kept.content?.artifact<Int>("rows"))
        assertEquals(lines.length, kept.fullLength)
        assertEquals("paid 500", done.toolCalls.last().content?.text)
    }

    @Test
    fun `a read whose end the store does not take fails the run, and is not told as done`() = runBlocking {
        val script = TurnScript(calls(report("c1")))
        val refusing = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                throw IOException("disk full")
        }

        val failed = assertFailsWith<IOException> { start(agent(script, refusing)) }

        assertEquals("disk full", failed.message)
        assertEquals(emptyList(), steps())
        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner)).result
        assertEquals(listOf("orders", "orders"), ran)
        assertEquals(1, done.toolCalls.size)
    }

    @Test
    fun `a run without a turn keeps no step`() = runBlocking {
        val script = TurnScript(calls(report("c1")))

        val result = agent(script).invoke("Report", alice)

        assertEquals(lines, result.toolCalls.single().fullText)
        assertNull(store.loadRun(result.runId))
    }

    @Test
    fun `a call limit counts a kept read once over a resume`() = runBlocking {
        val script = TurnScript(calls(report("c1"), pay("c2", 500)), calls(report("c3")))
        val limits: AgentBuilder<Customer>.() -> Unit = { middleware { use(toolCallLimitMiddleware("read_report", 2)) } }
        val waiting = assertIs<Turn.AwaitingApproval>(start(agent(script, settings = limits))).approvals.single()

        val done = agent(script, settings = limits).resume("r1", alice, aliceOwner, ApprovalDecision.approve(waiting.approvalId, by = "bob"))

        assertIs<Turn.Completed>(done)
        assertEquals(2, ran.size)
    }
}
