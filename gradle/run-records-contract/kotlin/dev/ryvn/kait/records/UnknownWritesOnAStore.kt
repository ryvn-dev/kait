@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.records

import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.OpenWrite
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.core.runScope
import dev.ryvn.kait.core.settledBy
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope as agentScope
import dev.ryvn.kait.start
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Invoice(val order: String)

/**
 * A write whose outcome nobody knows, from the call that lost its answer to the person or the job that settles it: the
 * caller, the model, the next process and the stored run say the same of it, and nothing repeats or drops it.
 */
abstract class UnknownWritesOnAStore {
    /** The storage of one test, new and empty; [Storage.process] opens it again, as another process does. */
    protected abstract fun newStorage(clock: Clock): Storage

    protected fun interface Storage {
        fun process(): ExecutionStore
    }

    protected val at: Instant = Instant.parse("2020-01-05T10:00:00Z")
    internal val clock = PinnedClock(at)
    protected val storage: Storage by lazy { newStorage(clock) }
    protected val system: CountingSystem = CountingSystem()

    private val alice = TurnOwner(principal = "alice", tenant = "acme")
    private val step = StepKey("tool-call:0:0", 0)

    /** What the models read as the results of their calls. */
    private val read = mutableListOf<String>()

    /** An agent that calls [tool] for an order, once more when it reads that nothing was done, and then says what it read. */
    private fun paying(store: ExecutionStore = storage.process(), tool: String = "pay"): SimpleAgent = createAgent {
        model = FakeModel { request ->
            val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
            outputs.lastOrNull()?.let { read += it.text }
            if (outputs.isEmpty() || outputs.last().text == NOT_MADE && outputs.size == 1) {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c${outputs.size}", tool, order))))
            } else {
                ModelResponse(Message.Assistant("read: ${outputs.last().text}"))
            }
        }
        maxRetries = 0
        timeout = 2.minutes
        executionStore = store
        tools {
            writeTool<Invoice>(
                tool, "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { invoice, _ -> "$tool:${invoice.order}" },
            ) { _, _, key -> system.act(key, "receipt 7") }
        }
    }

    private val order: JsonObject = buildJsonObject { put("order", "7") }

    private suspend fun leaveUnknown(runId: String, agent: SimpleAgent = paying()): ExecutionConflictException {
        system.failNext(IOException("reset"))
        return assertFailsWith<ExecutionConflictException> { agent.start("Pay", runId, owner = alice) }
    }

    private suspend fun endOf(runId: String, step: StepKey = this.step): StepRecord = storage.process().loadRun(runId)!!.steps.single { it.step == step }

    private fun StepRecord.settler(): Triple<String?, String?, Instant?> = settledBy.let { Triple(it?.by, it?.note, it?.at) }

    @Test
    fun `everybody is told the same of an unknown write until a person settles it as done, and it is never made again`(): Unit = runBlocking {
        system.loseNextAnswer()
        val first = assertFailsWith<ExecutionConflictException> { paying().start("Pay", "r1", owner = alice) }

        val unknown = assertNotNull(first.unknown)
        assertEquals(WriteOutcome.Unknown("pay:7", UnknownWhy.NoCheck, at, at.plusSeconds(150)), unknown)
        assertEquals(listOf(unknown), first.toolCalls.map { it.unknown }, "the calls of the turn")
        assertEquals(listOf("Error: ${unknown.forTheModel}"), read, "the model")

        val running = assertFailsWith<ExecutionConflictException> { paying().resume("r1", alice) }
        val still = WriteOutcome.Unknown("pay:7", UnknownWhy.StillRunning, at, at.plusSeconds(150))
        assertEquals(ExecutionConflictReason.StepRunning to still, running.reason to running.unknown, "another process, before the lease ends")
        assertEquals(still, storage.process().openWrites().single().unknown)

        clock.advance(Duration.ofHours(1))
        repeat(2) {
            val again = assertFailsWith<ExecutionConflictException> { paying().resume("r1", alice) }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown to unknown, again.reason to again.unknown, "another process")
        }
        assertEquals(listOf(unknown), storage.process().loadRun("r1")!!.toolWrites().map { it.unknown }, "the stored run")
        val listed = storage.process().openWrites().single()
        assertEquals(listOf<Any?>("r1", step, "pay", alice, unknown), listOf(listed.runId, listed.step, listed.toolName, listed.owner, listed.unknown))
        assertEquals(1, system.calls.size)

        storage.process().reconcileCompleted("r1", step, "receipt 7", by = "ann@acme", note = "It is on the bank's list.")

        assertEquals(Triple("ann@acme", "It is on the bank's list.", clock.instant()), endOf("r1").settler())
        assertEquals(emptyList(), storage.process().openWrites())
        val done = assertIs<Turn.Completed>(paying().resume("r1", alice)).result
        assertEquals("read: receipt 7", done.text)
        assertTrue(done.allWritesCompleted)
        assertNull(done.toolCalls.single().unknown)
        assertEquals(1, system.calls.size)
        assertEquals(Triple("ann@acme", "It is on the bank's list.", clock.instant()), endOf("r1").settler(), "it stays in the finished run")
    }

    @Test
    fun `a write settled as not done is made one time when the model asks for it again`(): Unit = runBlocking {
        leaveUnknown("r1")
        clock.advance(Duration.ofHours(1))

        storage.process().reconcileFailed("r1", step, NOT_MADE, by = "ann@acme")

        assertEquals(Triple("ann@acme", null, clock.instant()), endOf("r1").settler())
        assertEquals("read: receipt 7", assertIs<Turn.Completed>(paying().resume("r1", alice)).result.text)
        assertEquals(listOf("pay:7"), system.effects)
        assertEquals(2, system.calls.size)
        assertEquals(RunStatus.Finished, storage.process().loadRun("r1")!!.run.status)
    }

    @Test
    fun `the second person who settles a write with another answer is refused, and the first answer stays`(): Unit = runBlocking {
        leaveUnknown("done")
        leaveUnknown("not-done", paying(tool = "mail"))
        clock.advance(Duration.ofHours(1))
        storage.process().reconcileCompleted("done", step, "receipt 7", by = "ann@acme")
        storage.process().reconcileFailed("not-done", step, NOT_MADE, by = "ann@acme")

        val other = assertFailsWith<ExecutionConflictException> { storage.process().reconcileFailed("done", step, NOT_MADE, by = "bob@acme") }
        val late = assertFailsWith<ExecutionConflictException> { storage.process().reconcileCompleted("not-done", step, "receipt 7", by = "bob@acme") }

        assertEquals(listOf(ExecutionConflictReason.StepCompleted, ExecutionConflictReason.StepFailed), listOf(other.reason, late.reason))
        assertTrue("the recorded one stands: ask the other system which is right" in other.message!!, other.message)
        for (runId in listOf("done", "not-done")) assertEquals("ann@acme", endOf(runId).settledBy?.by)
        assertIs<StepRecord.Completed>(endOf("done"))
        assertIs<StepRecord.Failed>(endOf("not-done"))
    }

    @Test
    fun `a later check that finds the effect settles the write without a person`(): Unit = runBlocking {
        system.loseNextAnswer()
        assertFailsWith<ExecutionConflictException> { paying().start("Pay", "r1", owner = alice) }
        system.loseNextAnswer()
        storage.process().recordedWrite("refund-42", "refund", "42") { system.act(it, "receipt 8") }

        // A job asks the other system about each open write, and records only what it finds.
        val store = storage.process()
        for (write in store.openWrites()) {
            system.find(write.unknown.key)?.let { store.reconcileCompleted(write.runId, write.step, it, by = "nightly job") }
        }

        assertEquals("read: receipt 7", assertIs<Turn.Completed>(paying().resume("r1", alice)).result.text)
        assertEquals(WriteOutcome.Done("receipt 8", repeated = true), storage.process().recordedWrite("refund-42", "refund", "42") { system.act(it) })
        assertEquals(2, system.calls.size)
        assertEquals("nightly job", endOf("r1").settledBy?.by)
    }

    @Test
    fun `openWrites lists what is open over the runs of every agent, the oldest first, page by page`(): Unit = runBlocking {
        val store = storage.process()
        leaveUnknown("r9")
        clock.advance(Duration.ofMinutes(1))
        store.recordedWrite<String>("refund-42", "refund", "42") { throw IOException("reset") }
        clock.advance(Duration.ofMinutes(1))
        assertFailsWith<UnknownToolOutcomeException> {
            store.runScope("order-1") { durableStep<String>("ship", 1, boundTo = "7") { throw IOException("reset") } }
        }
        clock.advance(Duration.ofMinutes(1))
        assertIs<ApprovalCall.Unknown>(approved("scope-1"))
        clock.advance(Duration.ofMinutes(1))
        leaveUnknown("r1", paying(tool = "mail"))
        assertIs<Turn.Completed>(paying().start("Pay", "finished", owner = alice))

        val all = store.openWrites()

        val began = List(5) { at.plusSeconds(60L * it) }
        assertEquals(began, all.map { it.unknown.since })
        assertEquals(listOf("r9", "refund-42", "order-1", "scope-1", "r1"), all.map { it.runId })
        assertEquals(listOf(step, StepKey("refund", 1), StepKey("ship", 1), StepKey("pay-7", 1), step), all.map { it.step })
        assertEquals(listOf("pay", null, null, "pay", "mail"), all.map { it.toolName })
        assertEquals(listOf(alice, null, null, null, alice), all.map { it.owner })
        assertEquals(listOf("pay:7", "refund-42:refund@1", "order-1:ship@1", "pay:7", "mail:7"), all.map { it.unknown.key })
        assertEquals(UnknownWhy.NoCheck to UnknownWhy.StillRunning, all.first().unknown.why to all.last().unknown.why)

        val pages = mutableListOf<List<OpenWrite>>()
        do pages += store.openWrites(limit = 2, after = pages.lastOrNull()?.last()) while (pages.last().isNotEmpty())
        assertEquals(listOf(2, 2, 1, 0), pages.map { it.size })
        assertEquals(all, pages.flatten())
    }

    /** The call of "pay" after an approval in a run scope, with the approval given. */
    private suspend fun approved(runId: String): ApprovalCall {
        val waiting = assertIs<ApprovalCall.Waiting>(callPay(runId))
        storage.process().decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        system.failNext(IOException("reset"))
        return callPay(runId)
    }

    private suspend fun callPay(runId: String): ApprovalCall = storage.process().let { store ->
        paying(store).agentScope(store, runId) {
            callAfterApproval("pay-7", 1, "pay", order, "alice", "acme", "order@1", at.plusSeconds(86_400))
        }
    }

    @Test
    fun `an approved call that lost its answer is Unknown, then refused with the same state, and Done once it is settled`(): Unit = runBlocking {
        val open = assertIs<ApprovalCall.Unknown>(approved("scope-1"))
        assertEquals(listOf<Any?>(StepKey("pay-7", 1), "pay:7", UnknownWhy.NoCheck, at), listOf(open.step, open.unknown.key, open.unknown.why, open.unknown.since))
        clock.advance(Duration.ofHours(1))
        val again = assertFailsWith<ExecutionConflictException> { callPay("scope-1") }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown to open.unknown, again.reason to again.unknown)

        storage.process().reconcileCompleted("scope-1", open.step, "receipt 7", note = "Asked the bank by telephone.")

        val done = assertIs<ApprovalCall.Done>(callPay("scope-1")).result
        assertEquals("receipt 7" to ToolCallOutcome.Completed, done.text to done.outcome)
        assertEquals(Triple(null, "Asked the bank by telephone.", clock.instant()), endOf("scope-1", open.step).settler())
        assertEquals(1, system.calls.size)
    }

    @Test
    fun `who settled a write and why are short texts, and a write settled without them says nothing of it`(): Unit = runBlocking {
        leaveUnknown("r1")
        leaveUnknown("r2", paying(tool = "mail"))
        clock.advance(Duration.ofHours(1))
        for (bad in listOf("", " ", "two\nlines", "x".repeat(1001))) {
            val by = assertFailsWith<IllegalArgumentException> { storage.process().reconcileCompleted("r1", step, "receipt 7", by = bad) }
            assertTrue(by.message!!.startsWith("by must be text of 1 to 1000 characters on one line"), by.message)
            val note = assertFailsWith<IllegalArgumentException> { storage.process().reconcileFailed("r1", step, NOT_MADE, note = bad) }
            assertTrue(note.message!!.startsWith("note must be text of 1 to 1000 characters on one line"), note.message)
        }
        assertIs<StepRecord.Started>(endOf("r1"))

        val long = "x".repeat(1000)
        storage.process().reconcileCompleted("r1", step, "receipt 7", by = long, note = long)
        storage.process().reconcileCompleted("r2", step, "receipt 7")

        assertEquals(Triple(long, long, clock.instant()), endOf("r1").settler())
        assertNull(endOf("r2").settledBy)
        val plain = assertIs<JsonObject>(assertIs<StepRecord.Completed>(endOf("r2")).result)
        assertEquals(setOf("v", "outcome", "text"), plain.keys)
    }

    private companion object {
        const val NOT_MADE = "The bank has no such payment."
    }
}
