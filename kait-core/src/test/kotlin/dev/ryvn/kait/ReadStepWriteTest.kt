@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class QuotedOrder(val order: String)

/** The block of a read step may run again, so no write tool runs in it, by whatever way it is called. */
class ReadStepWriteTest {
    private val store = InMemoryExecutionStore()
    private val asked = mutableListOf<String>()
    private val refunded = mutableListOf<String>()
    private val order = buildJsonObject { put("order", "o-1") }

    private val definitions: ToolsBuilder<Unit>.() -> Unit = {
        writeTool<QuotedOrder>(
            "refund", "Refund an order", allow = { input, _ -> asked += input.order; ToolDecision.Allow },
            idempotencyKey = { input, _ -> "refund:${input.order}" },
        ) { input, _, _ -> refunded += input.order; "refunded" }
        writeTool<QuotedOrder>(
            "refund_approved", "Refund an order once a person approved", allow = { input, _ -> asked += input.order; ToolDecision.Allow },
            idempotencyKey = { input, _ -> "refund:${input.order}" },
            approval = requireApproval(
                principal = { _, _ -> "sam" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                approvers = { _, _ -> true }, expiresIn = 10.minutes,
            ),
        ) { input, _, _ -> refunded += input.order; "refunded" }
        readTool<QuotedOrder>("status", "Read the status of an order") { input -> "${input.order} is paid" }
    }

    private fun agent(vararg steps: FakeStep): SimpleAgent = createAgent {
        model = if (steps.isEmpty()) FakeModel.scripted("unused") else FakeModel.ofSteps(*steps)
        maxRetries = 0
        executionStore = store
        tools(definitions)
    }

    private val declared = ToolsBuilder<Unit>().apply(definitions).build()

    /** Runs [block] in a read step and returns the refusal that ended it; nothing was asked, run or recorded. */
    private suspend fun refused(runId: String = "r1", block: suspend KaitRunScope<Unit>.() -> Unit): KaitConfigurationException {
        var runs = 0
        val refusal = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, runId) {
                readStep<String>("quote", 2, "o-1", ToolRetryPolicy.Transient(3, 1.milliseconds)) { runs++; block(); "never" }
            }
        }
        assertEquals("KAIT-E146", refusal.code)
        assertTrue("read step 'quote' version 2 of run '$runId'" in refusal.message!!, refusal.message)
        assertEquals(1, runs)
        assertEquals(emptyList(), asked)
        assertEquals(emptyList(), refunded)
        assertNull(store.loadRun(runId)!!.stepRecord(StepKey("quote", 2)))
        return refusal
    }

    @Test
    fun `a write through the scope's tool port is refused before its allow check is asked`() = runTest {
        val refusal = refused { tools.call(ToolCall("c1", "refund", order), step = 0, index = 0) }

        assertTrue("Write tool 'refund' was called" in refusal.message!!, refusal.message)
        refused { tools.call(ToolCall("c1", "refund_approved", order), step = 0, index = 0) }
        refused { childScope { coroutineScope { async { tools.call(ToolCall("c1", "refund", order), step = 0, index = 0) }.await() } } }
    }

    @Test
    fun `a write an agent makes in the block is refused, in a plain run, a stored turn and one that waits for a person`() = runTest {
        for (tool in listOf("refund", "refund_approved")) {
            val writer = agent(FakeStep.toolCall(tool, order), FakeStep.reply("done"))
            refused { writer.start("Refund o-1", runId = "turn-$tool", owner = TurnOwner("sam", tenant = "acme")) }
            assertEquals(emptyList(), store.loadRun("turn-$tool")?.approvals.orEmpty())
        }
        refused { agent(FakeStep.toolCall("refund", order), FakeStep.reply("done")).invoke("Refund o-1") }
    }

    @Test
    fun `a write in a read step inside another names the inner one and ends both`() = runTest {
        val refusal = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, "r1") {
                readStep<String>("outer", 1, boundTo = "o-1") {
                    readStep<String>("inner", 1, boundTo = "o-1") { tools.call(ToolCall("c1", "refund", order), step = 0, index = 0).text }
                }
            }
        }

        assertEquals("KAIT-E146", refusal.code)
        assertTrue("read step 'inner'" in refusal.message!!, refusal.message)
        assertEquals(emptyList(), store.loadRun("r1")!!.steps)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `a durable step and a call after approval are refused in the block, of this run and of another`() = runTest {
        val other = agent()
        val durable = refused { durableStep<String>("charge", 1, boundTo = "o-1") { refunded += "o-1"; "charged" } }
        assertTrue("Durable step 'charge' was called" in durable.message!!, durable.message)
        refused { other.runScope(store, "other") { durableStep<String>("charge", 1, boundTo = "o-1") { refunded += "o-1"; "charged" } } }
        val approval = refused {
            callAfterApproval("refund", 1, "refund_approved", order, "sam", "acme", "1", Instant.now().plusSeconds(600))
        }
        assertTrue("callAfterApproval 'refund' was called" in approval.message!!, approval.message)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
        assertEquals(emptyList(), store.loadRun("r1")!!.steps)
    }

    @Test
    fun `a write through a path that skips the agent is refused in the block`() = runTest {
        val refund = declared.single { it.name == "refund" }
        val managed = ToolsBuilder<Unit>().apply(definitions).buildManaged().single { it.name == "refund" }

        refused { managed.call(order, Unit) }
        refused { declared.asUnmanagedPort(Unit, "elsewhere").call(ToolCall("c1", "refund", order), 0, 0) }
        refused {
            val denied = assertIs<ToolAdmission.Denied>(refund.admit(order, Unit))
            throw denied.error
        }
        refused {
            val denied = assertIs<ToolAdmission.Denied>(declared.single { it.name == "refund_approved" }.admit(order, Unit))
            throw denied.error
        }
    }

    @Test
    fun `a write admitted before the block does not run in it, and stays usable after it`() = runTest {
        val admitted = assertIs<ToolAdmission.Admitted>(declared.single { it.name == "refund" }.admit(order, Unit))
        asked.clear()

        refused { admitted.execute("refund:o-1") }

        assertEquals("refunded", admitted.execute("refund:o-1"))
        assertEquals(listOf("o-1"), refunded)
    }

    @Test
    fun `reads run in the block, and a repeated block may read something else at the same step and index`() = runTest {
        var runs = 0
        val status = agent().runScope(store, "r1") {
            readStep<String>("quote", 1, "o-1", ToolRetryPolicy.Transient(3, 1.milliseconds)) {
                val read = tools.call(ToolCall("c1", "status", buildJsonObject { put("order", "o-${++runs}") }), step = 0, index = 0)
                if (runs == 1) throw IOException("reset")
                read.text
            }
        }

        assertEquals("o-2 is paid", status)
        val managed = ToolsBuilder<Unit>().apply(definitions).buildManaged().single { it.name == "status" }
        val outside = agent().runScope(store, "r2") {
            readStep<String>("quote", 1, boundTo = "o-1") {
                managed.call(order, Unit) + ", " + agent(FakeStep.toolCall("status", order), FakeStep.reply("paid")).invoke("Paid?").text
            }
        }
        assertEquals("o-1 is paid, paid", outside)
    }

    @Test
    fun `the write runs after the read step, with what it returned`() = runTest {
        suspend fun refund(): String = agent().runScope(store, "r1") {
            val chosen = readStep<JsonObject>("choose", 1, boundTo = "o-1") { order }
            durableStep<String>("refund", 1, boundTo = chosen) { tools.call(ToolCall("c1", "refund", chosen), step = 0, index = 0).text }
        }

        assertEquals("refunded", refund())
        assertEquals("refunded", refund())
        assertEquals(listOf("o-1"), refunded)
    }
}
