@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.LeaseTiming
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.recoverTurns
import dev.ryvn.kait.core.turnOwner
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A turn that is at work holds the lease of its run, so nobody else goes on with it, and recoverTurns goes on with the ones
 * whose worker is gone. A worker that was killed is one that never renews: its call hangs while the store's clock moves on.
 */
class RecoverTurnsTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()

    private fun agent(model: ChatModel, booking: BookingTool = BookingTool.Plain, on: ExecutionStore = store): Agent<Customer> =
        desk.agent(model, on, booking = booking) { maxRetries = 0 }

    private fun pass(seconds: Long) = clock.set(clock.instant().plusSeconds(seconds))

    private fun reply(text: String) = ModelResponse(Message.Assistant(text))

    private suspend fun Agent<Customer>.begin(runId: String = "r1") = start("Book it", Customer("alice"), runId, owner = aliceOwner)

    private suspend fun Agent<Customer>.recover(limit: Int = 100, evenWithChangedAgent: Boolean = false) =
        recoverTurns(limit, evenWithChangedAgent) { owner -> Customer(owner!!.principal) }

    /** A model that says in [asked] that it was asked and answers "first" once [go] is done. */
    private fun held(asked: CompletableDeferred<Unit>, go: CompletableDeferred<Unit>) = FakeModel {
        asked.complete(Unit)
        go.await()
        reply("first")
    }

    private val unasked = FakeModel { error("this model must not be asked") }

    /** Starts turn [runId] on a worker that is killed while its model answers. */
    private suspend fun CoroutineScope.killedInItsModelCall(runId: String): Deferred<*> {
        val asked = CompletableDeferred<Unit>()
        val worker = async { runCatching { agent(FakeModel { asked.complete(Unit); awaitCancellation() }).begin(runId) } }
        asked.await()
        return worker
    }

    /** Leaves turn [runId] stopped after its start, its lease given up. */
    private suspend fun stopped(runId: String, on: Agent<Customer> = agent(FakeModel { throw ProviderException(503, "cut off") })) {
        val failure = assertFailsWith<Exception> { on.begin(runId) }
        assertEquals(RunStatus.Running, store.loadRun(runId)!!.run.status, "$runId: $failure")
    }

    @Test
    fun `a turn at work is refused to a second worker before its model is asked, and the first caller gets the answer`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val first = async { agent(held(asked, go)).begin() }
        asked.await()

        val refused = assertFailsWith<ExecutionConflictException> { agent(unasked).resume("r1", Customer("alice"), aliceOwner) }
        val until = at("10:00").plusSeconds(30)
        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertNull(refused.step)
        assertEquals(until, refused.leaseUntil)
        assertContains(refused.message!!, until.toString())
        assertEquals(listOf<RecoveredTurn>(), agent(unasked).recover().filterNot { it is RecoveredTurn.StillRunning && it.until == until })

        go.complete(Unit)
        assertEquals("first", assertIs<Turn.Completed>(first.await()).result.text)
    }

    /** Why a second start of turn "r1" is refused, by `start` as by `streamTurn`; neither asks its model. */
    private suspend fun startedAgain(): ExecutionConflictException {
        val streamed = assertFailsWith<ExecutionConflictException> {
            agent(unasked).streamTurn("Book it", Customer("alice"), "r1", owner = aliceOwner).collect()
        }
        val started = assertFailsWith<ExecutionConflictException> { agent(unasked).begin() }
        assertEquals(started.reason to started.leaseUntil, streamed.reason to streamed.leaseUntil)
        assertNull(started.step)
        return started
    }

    @Test
    fun `a second start of a turn at work is StepRunning until its lease ends, and the first caller gets the answer`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val first = async { agent(held(asked, go)).begin() }
        asked.await()

        val refused = startedAgain()

        assertEquals(ExecutionConflictReason.StepRunning to at("10:00").plusSeconds(30), refused.reason to refused.leaseUntil)
        go.complete(Unit)
        assertEquals("first", assertIs<Turn.Completed>(first.await()).result.text)
    }

    @Test
    fun `a second start of a turn whose worker was killed is StepRunning for 30 seconds, then StaleVersion, and a resume goes on`() = runBlocking<Unit> {
        val killed = killedInItsModelCall("r1")

        pass(29)
        val leased = startedAgain()
        pass(1)
        val over = startedAgain()

        assertEquals(ExecutionConflictReason.StepRunning to at("10:00").plusSeconds(30), leased.reason to leased.leaseUntil)
        assertEquals(ExecutionConflictReason.StaleVersion to null, over.reason to over.leaseUntil)
        val resumed = agent(FakeModel { reply("second") }).resume("r1", Customer("alice"), aliceOwner)
        assertEquals("second", assertIs<Turn.Completed>(resumed).result.text)
        killed.cancel()
    }

    @Test
    fun `a model call that blocks the only thread of its caller for longer than the lease keeps the turn`() {
        val real = InMemoryExecutionStore().also { it.leaseTiming = LeaseTiming(3_000, 300.milliseconds, 2_900.milliseconds) }
        val asked = CountDownLatch(1)
        var requests = 0
        val blocking = FakeModel {
            requests++
            asked.countDown()
            Thread.sleep(4_500)
            reply("late")
        }
        val caller = CompletableFuture.supplyAsync({ runBlocking { agent(blocking, on = real).begin() } }, { Thread(it).start() })
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        Thread.sleep(3_800)

        val refused = runBlocking {
            assertFailsWith<ExecutionConflictException> { agent(unasked, on = real).resume("r1", Customer("alice"), aliceOwner) }
        }

        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertEquals("late", assertIs<Turn.Completed>(caller.get(20, TimeUnit.SECONDS)).result.text)
        assertEquals(1, requests)
    }

    @Test
    fun `a turn that waits for a person holds no lease and is left alone`() = runBlocking<Unit> {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(agent(script.model(), BookingTool.NeedsPerson).begin())
        assertNull(store.leaseState("r1")!!.second)

        assertEquals(emptyList(), agent(unasked, BookingTool.NeedsPerson).recover())

        val approve = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")
        assertIs<Turn.Completed>(agent(script.model(), BookingTool.NeedsPerson).resume("r1", Customer("alice"), aliceOwner, approve))
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `the turn of a killed worker is free once its lease ended, and the owner comes from the store`() = runBlocking<Unit> {
        val worker = killedInItsModelCall("r1")
        pass(seconds = 29)
        assertEquals(at("10:00").plusSeconds(30), assertIs<RecoveredTurn.StillRunning>(agent(unasked).recover().single()).until)
        assertEquals(aliceOwner, store.loadRun("r1")!!.turnOwner())

        pass(seconds = 1)
        val recovered = agent(FakeModel { reply("second") }).recover().single()

        assertEquals("second", assertIs<Turn.Completed>(assertIs<RecoveredTurn.Resumed>(recovered).turn).result.text)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertEquals(emptyList(), agent(unasked).recover())
        worker.cancel()
    }

    @Test
    fun `a write of a killed worker is waited for, then returned, and never sent again or settled`() = runBlocking<Unit> {
        val script = TurnScript(calls(book("c1")))
        desk.hold = CompletableDeferred()
        val worker = async { runCatching { agent(script.model()).begin() } }
        while (store.loadRun("r1")?.outcomeUnknown.isNullOrEmpty()) delay(5)
        val writeEnds = Instant.parse(store.loadRun("r1")!!.outcomeUnknown.single().leaseText())

        pass(seconds = 31)
        assertEquals(writeEnds, assertIs<RecoveredTurn.StillRunning>(agent(unasked).recover().single()).until)

        clock.set(writeEnds)
        repeat(2) {
            val left = assertIs<RecoveredTurn.NeedsAPerson>(agent(unasked).recover().single())
            assertEquals(listOf("book:alice:hotel-1:200"), left.openWrites.map { it.idempotencyKey })
            assertEquals(listOf(ToolCallOutcome.Unknown), left.openWrites.map { it.outcome })
        }
        assertEquals(1, store.loadRun("r1")!!.outcomeUnknown.size)
        assertEquals(emptyList(), desk.ops)

        store.reconcileCompleted("r1", store.loadRun("r1")!!.outcomeUnknown.single().step, "booked hotel-1")
        assertIs<Turn.Completed>(assertIs<RecoveredTurn.Resumed>(agent(script.model()).recover().single()).turn)
        assertEquals(emptyList(), desk.ops)
        worker.cancel()
    }

    @Test
    fun `a turn that waits for a person over an earlier write without a known end is returned with that write`() = runBlocking<Unit> {
        desk.onNote = { throw IOException("connection reset") }
        val script = TurnScript(calls(note("c1", "late arrival")), calls(book("c2")))
        val pending = assertIs<Turn.AwaitingApproval>(agent(script.model(), BookingTool.NeedsPerson).begin()).approvals.single()
        val write = store.loadRun("r1")!!.outcomeUnknown.single()
        val until = Instant.parse(write.leaseText())

        assertEquals(until, assertIs<RecoveredTurn.StillRunning>(agent(unasked, BookingTool.NeedsPerson).recover().single()).until)
        clock.set(until)
        val left = assertIs<RecoveredTurn.NeedsAPerson>(agent(unasked, BookingTool.NeedsPerson).recover().single())
        assertEquals(listOf(write.step to "note:alice:late arrival"), left.openWrites.map { it.step to it.idempotencyKey })

        store.reconcileCompleted("r1", write.step, "noted")
        assertEquals(emptyList(), agent(unasked, BookingTool.NeedsPerson).recover())
        assertEquals(listOf(pending.approvalId), store.loadRun("r1")!!.approvals.map { it.approvalId })
    }

    @Test
    fun `of two jobs at once exactly one resumes each turn, also one that comes to wait for a person`() = runBlocking<Unit> {
        val runs = List(20) { "r%02d".format(it) }
        for (run in runs) stopped(run, agent(FakeModel { throw ProviderException(503, "cut off") }, BookingTool.NeedsPerson))
        val asked = CopyOnWriteArrayList<String>()
        val turn = AtomicInteger()
        val model = FakeModel { request ->
            asked += "asked"
            if (turn.getAndIncrement() % 2 == 0) calls(book("c1")) else reply("done")
        }

        val jobs = List(2) { async(Dispatchers.Default) { agent(model, BookingTool.NeedsPerson).recover() } }.awaitAll()

        assertEquals(runs, jobs.flatten().filterIsInstance<RecoveredTurn.Resumed>().map { it.runId }.sorted())
        assertEquals(runs.size, asked.size, "each turn asked its model once")
        assertTrue(jobs.flatten().all { it is RecoveredTurn.Resumed || it is RecoveredTurn.StillRunning }, "$jobs")
    }

    @Test
    fun `the turn of another agent on the same store is refused and not continued`() = runBlocking<Unit> {
        val other = createAgent<Customer> {
            model = FakeModel { throw ProviderException(503, "cut off") }
            executionStore = store
            maxRetries = 0
            maxSteps = 3
        }
        stopped("others", other)
        stopped("own")

        val found = agent(FakeModel { reply("done") }).recover().associateBy { it.runId }

        assertEquals("KAIT-E221", assertIs<KaitConfigurationException>(assertIs<RecoveredTurn.Refused>(found["others"]).error).code)
        assertIs<RecoveredTurn.Resumed>(found["own"])
        assertEquals(RunStatus.Running, store.loadRun("others")!!.run.status)
        val told = agent(FakeModel { reply("done") }).recover(evenWithChangedAgent = true).single()
        assertIs<Turn.Completed>(assertIs<RecoveredTurn.Resumed>(told).turn)
    }

    @Test
    fun `resume alone does not notice that a turn at work was another agent's`() = runBlocking<Unit> {
        val other = createAgent<Customer> {
            model = FakeModel { throw ProviderException(503, "cut off") }
            executionStore = store
            maxRetries = 0
            maxSteps = 3
        }
        stopped("others", other)

        assertIs<Turn.Completed>(agent(FakeModel { reply("done") }).resume("others", Customer("alice"), aliceOwner))
    }

    @Test
    fun `a turn started without a lease is refused, and resume still continues it`() = runBlocking<Unit> {
        stopped("r1", agent(FakeModel { throw ProviderException(503, "cut off") }, on = store.withoutLeases()))

        for (even in listOf(false, true)) {
            val refused = assertIs<RecoveredTurn.Refused>(agent(unasked).recover(evenWithChangedAgent = even).single())
            assertEquals("KAIT-E221", assertIs<KaitConfigurationException>(refused.error).code)
        }

        assertIs<Turn.Completed>(agent(FakeModel { reply("done") }).resume("r1", Customer("alice"), aliceOwner))
    }

    @Test
    fun `one turn whose context or resume fails does not stop the others, and the limit counts what was taken up`() = runBlocking<Unit> {
        for (run in listOf("a", "b", "c")) stopped(run)
        val gone = IllegalStateException("no such user")
        var first = true

        val found = agent(FakeModel { if (it.runs() == 1) throw IOException("down") else reply("done") }).recoverTurns(limit = 2) {
            if (first) throw gone.also { first = false } else Customer("alice")
        }

        assertEquals(listOf("a", "b", "c"), found.map { it.runId })
        assertEquals(gone.message, assertIs<RecoveredTurn.Refused>(found[0]).error.message)
        assertIs<RecoveredTurn.Refused>(found[1])
        assertIs<RecoveredTurn.Resumed>(found[2])
        assertFailsWith<IllegalArgumentException> { agent(unasked).recover(limit = 0) }
    }

    private val rounds = AtomicInteger()

    private fun ModelRequest.runs(): Int = rounds.incrementAndGet().also { check(messages.isNotEmpty()) }

    @Test
    fun `runs that are no turn at work are left out, and a store without leases is refused`() = runBlocking<Unit> {
        store.saveRun("plan", RunStatus.Running, JsonPrimitive("mine"), RunSnapshot.NO_VERSION)
        assertIs<Turn.Completed>(agent(FakeModel { reply("done") }).begin("done"))
        assertEquals(emptyList(), agent(unasked).recover())
        assertNull(store.loadRun("plan")!!.turnOwner())

        for (without in listOf(null, store.withoutLeases())) {
            val refused = assertFailsWith<KaitConfigurationException> { desk.agent(unasked, without, booking = BookingTool.Plain).recover() }
            assertEquals("KAIT-E220", refused.code)
        }
    }

    @Test
    fun `the run id of a turn that was evicted is refused to a new turn with a text that says what to do`() = runBlocking<Unit> {
        val small = InMemoryExecutionStore(maxRuns = 1)
        assertIs<Turn.Completed>(agent(FakeModel { reply("done") }, on = small).begin("r1"))
        assertIs<Turn.Completed>(agent(FakeModel { reply("done") }, on = small).begin("r2"))
        assertNull(small.loadRun("r1"))

        val refused = assertFailsWith<ExecutionConflictException> { agent(unasked, on = small).begin("r1") }

        assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
        assertContains(refused.message!!, "Use a new run id for new work")
    }

    private fun StepRecord.leaseText(): String =
        ((this as StepRecord.Started).intent as JsonObject).getValue("leaseUntil").let { (it as JsonPrimitive).content }
}
