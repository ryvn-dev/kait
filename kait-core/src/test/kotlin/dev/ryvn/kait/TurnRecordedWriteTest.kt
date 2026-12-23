@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.reconcileCompleted
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * An approved write that started is told by its record when the turn resumes, whatever it changed: neither the version of
 * the business object it was approved for nor the tool's `allow` check is asked about what was already done.
 */
class TurnRecordedWriteTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val first = StepKey("tool-call:0:0", 0)
    private val second = StepKey("tool-call:0:1", 0)

    private fun agent(script: TurnScript, store: ExecutionStore = this.store): Agent<Customer> =
        desk.agent(script.model(), store, lease = 2.minutes)

    private fun outputs(turn: Turn.Completed): List<Message.ToolOutput> = turn.result.messages.filterIsInstance<Message.ToolOutput>()

    /** Starts [script]'s turn "r1" and approves every call it waits for. */
    private suspend fun approved(script: TurnScript) {
        assertIs<Turn.AwaitingApproval>(agent(script).start("Book it", alice, "r1", owner = aliceOwner)).approvals
            .forEach { store.decideApproval("r1", it.approvalId, approved = true, decidedBy = "manager-bob") }
    }

    /** Resumes the turn until its first write's outcome is stored, and stops there as its process would. */
    private suspend fun stoppedAfterOutcome(script: TurnScript) = stopped { agent(script, it).resume("r1", alice, aliceOwner) }

    /** Runs [block] over a store that stops it once it stored the outcome of a write. */
    private suspend fun stopped(block: suspend (ExecutionStore) -> Unit): Unit = coroutineScope {
        val stopping = StopAfterOutcome(store)
        stopping.job = launch(start = CoroutineStart.LAZY) { block(stopping) }
        stopping.job.join()
        assertTrue(stopping.job.isCancelled, "the turn ran to its end")
    }

    private class StopAfterOutcome(private val store: InMemoryExecutionStore) : RunLeases by store {
        lateinit var job: Job

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            store.completeStep(runId, step, result, expectedVersion)
            job.cancel()
            awaitCancellation()
        }
    }

    /** Leaves the approved booking started, its effect landed and its lease over, as a process that died in it. */
    private suspend fun diedInBooking(script: TurnScript) {
        assertFailsWith<IllegalStateException> { agent(script, CrashAfterStart(store)).resume("r1", alice, aliceOwner) }
        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(first))
    }

    @Test
    fun `a write that moved its own domain version is read back by the resumed turn`() = runBlocking {
        val script = TurnScript(calls(book("c1"), note("c2", "late arrival")))
        approved(script)
        desk.bookingChangesCatalog = true
        stoppedAfterOutcome(script)
        assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(first))

        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertEquals(listOf("booked hotel-1 for 200", "noted"), outputs(done).map { it.text })
        assertEquals(listOf("book hotel-1", "note late arrival"), desk.ops)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `an unknown write that moved its own domain version stays unknown until it is reconciled and is then read`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        approved(script)
        diedInBooking(script)
        desk.catalog = "#2"

        val running = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }
        clock.set(at("10:02"))
        val unknown = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }
        store.reconcileCompleted("r1", first, "booked hotel-1 for 200")
        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertEquals(ExecutionConflictReason.StepRunning, running.reason)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals("booked hotel-1 for 200", outputs(done).single().text)
        assertEquals(emptyList(), desk.ops, "the write ran again")
    }

    @Test
    fun `a sibling whose domain version an earlier write moved is refused by the resumed turn as by one that never stopped`() = runBlocking {
        val script = TurnScript(calls(book("c1", hotel = "hotel-1"), book("c2", hotel = "hotel-2")))
        approved(script)
        desk.bookingChangesCatalog = true
        stoppedAfterOutcome(script)
        assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(first))
        assertEquals(null, store.loadRun("r1")!!.stepRecord(second))

        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        val (one, two) = outputs(done)
        assertEquals("booked hotel-1 for 200", one.text)
        assertTrue(two.isError && "KAIT-E126" in two.text && "changed" in two.text, two.text)
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a rejection recorded before the domain version moved ends the call as rejected`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(agent(script).start("Book it", alice, "r1", owner = aliceOwner))
        agent(script).decide("r1", aliceOwner, ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-bob", message = "Too expensive"))
        desk.catalog = "#2"

        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertTrue("Too expensive" in outputs(done).single().text)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a recorded write is read back only for the turn's owner, whatever principal its binding would name now`(): Unit = runBlocking {
        val script = TurnScript(calls(book("c1"), note("c2", "late arrival")))
        approved(script)
        desk.bookingChangesCatalog = true
        stoppedAfterOutcome(script)

        val refused = assertFailsWith<ExecutionConflictException> {
            agent(script).resume("r1", Customer("mallory"), TurnOwner(principal = "mallory", tenant = "acme"))
        }
        assertEquals(listOf("book hotel-1"), desk.ops)
        val done = assertIs<Turn.Completed>(agent(script).resume("r1", Customer("alice-2"), aliceOwner))

        assertEquals(ExecutionConflictReason.RunNotFound, refused.reason)
        assertEquals("booked hotel-1 for 200", outputs(done).first().text)
        assertEquals(listOf("book hotel-1", "note late arrival"), desk.ops)
    }

    @Test
    fun `a completed write that allow would refuse now is told by its record, not as denied`() = runBlocking {
        val script = TurnScript(calls(book("c1"), note("c2", "late arrival")))
        approved(script)
        stoppedAfterOutcome(script)
        desk.allowBooking = { ToolDecision.Deny("hotel-1 is not open") }

        val items = agent(script).streamResume("r1", alice, aliceOwner).toList()

        val done = assertIs<Turn.Completed>(items.last())
        assertEquals(listOf("booked hotel-1 for 200", "noted"), outputs(done).map { it.text })
        assertEquals(outputs(done).map { it.text }, script.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text })
        val finished = items.filterIsInstance<TurnEvent.Progress>().map { it.event }.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(listOf("c2"), finished.map { it.id }, "a call read back from its record is told to the model only")
        assertEquals(listOf("book hotel-1", "note late arrival"), desk.ops)
    }

    @Test
    fun `a started write that allow would refuse now keeps the turn open until it is reconciled`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        approved(script)
        diedInBooking(script)
        desk.allowBooking = { ToolDecision.Deny("hotel-1 is not open") }

        val running = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }
        clock.set(at("10:02"))
        val unknown = assertFailsWith<ExecutionConflictException> { agent(script).resume("r1", alice, aliceOwner) }
        assertTrue(store.loadRun("r1")!!.run.status != RunStatus.Finished)
        store.reconcileCompleted("r1", first, "booked hotel-1 for 200")
        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertEquals(ExecutionConflictReason.StepRunning, running.reason)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals("booked hotel-1 for 200", outputs(done).single().text)
        assertEquals(1, script.requests.size - 1, "the model was asked with the outcome still unknown")
    }

    @Test
    fun `an approved write that never started is still refused when allow refuses it now`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        approved(script)
        desk.allowBooking = { ToolDecision.Deny("hotel-1 is not open") }

        val done = assertIs<Turn.Completed>(agent(script).resume("r1", alice, aliceOwner))

        assertTrue("hotel-1 is not open" in outputs(done).single().text)
        assertEquals(emptyList(), desk.ops)
        assertEquals(null, store.loadRun("r1")!!.stepRecord(first))
    }

    @Test
    fun `a child's write that moved its own domain version does not strand its parent`() = runBlocking {
        val shop = Shop()
        val parent = { on: ExecutionStore -> shop.parent(on, shop.child(on, approval = true)) }
        val paused = assertIs<Turn.AwaitingApproval>(parent(store).start("Buy a lamp", alice, "r1", owner = aliceOwner))
        shop.onReserve = { shop.stock = "stock@2" }
        stopped {
            parent(it).resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }

        val done = assertIs<Turn.Completed>(parent(store).resume("r1", alice, aliceOwner))

        assertEquals("parent got: reserved the lamp", done.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }
}
