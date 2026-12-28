@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes.recovery

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Runs the program of `docs/recipes/finish-stopped-runs.md`, and what the page says of an instance that was not gone. */
class FinishStoppedRunsTest {
    private class MovableClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun advance(seconds: Long) {
            now = now.plusSeconds(seconds)
        }
    }

    private class FakeBank : Bank {
        val made = mutableListOf<String>()
        var closed = true
        var beforeRefund: suspend () -> Unit = {}

        override suspend fun refund(order: String, cents: Long, key: String): String {
            beforeRefund()
            made += key
            return "refunded $cents"
        }

        override suspend fun find(key: String) = RefundState("refunded 6000".takeIf { key in made }, closed)
    }

    private val clock = MovableClock(Instant.parse("2027-03-01T09:00:00Z"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bank = FakeBank()
    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val key = "refund:order-1:6000"

    private fun script() = FakeModel.byRound(FakeStep.toolCall("refund", """{"order":"order-1","cents":6000}"""), FakeStep.reply("Done."))

    private suspend fun start(store: ExecutionStore, model: ChatModel = script()) =
        refundAgent(model, store, bank).start("Refund order-1", Staff("sam"), runId = "case-42", owner = owner)

    /** One pass of the job, in an instance of its own. */
    private suspend fun pass(model: ChatModel = script()): List<RecoveredTurn> =
        finishStoppedTurns(refundAgent(model, store, bank), store, bank)

    private fun FakeModel.toolAnswer(): Message.ToolOutput = requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    private suspend fun status() = store.loadRun("case-42")?.run?.status

    @Test
    fun `a refund that was made before the stop is recorded, not made again`() = runBlocking<Unit> {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }) }

        val early = assertIs<RecoveredTurn.StillRunning>(pass().single())
        assertEquals(clock.now.plusSeconds(150), early.until, "the write may still take effect until then")

        clock.advance(seconds = 150)
        assertEquals(listOf(key), assertIs<RecoveredTurn.NeedsAPerson>(pass().single()).openWrites.map { it.idempotencyKey })
        val model = script()
        assertIs<RecoveredTurn.Resumed>(pass(model).single())
        assertEquals(RunStatus.Finished, status())
        assertEquals("refunded 6000", model.toolAnswer().text)
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a refund that never reached the bank is recorded as failed once the bank says so, and the model reads that`() = runBlocking<Unit> {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAfter(StorePoint.StepStart) }) }
        clock.advance(seconds = 150)

        bank.closed = false
        repeat(2) { assertIs<RecoveredTurn.NeedsAPerson>(pass().single()) }
        assertEquals(1, store.loadRun("case-42")!!.outcomeUnknown.size, "not found is not yet not made")

        bank.closed = true
        assertIs<RecoveredTurn.NeedsAPerson>(pass().single())
        val model = script()
        assertIs<RecoveredTurn.Resumed>(pass(model).single())
        assertEquals(RunStatus.Finished, status())
        assertEquals(true, model.toolAnswer().isError)
        assertEquals(emptyList(), bank.made)
    }

    @Test
    fun `a run that stopped before its refund makes it once, in the first pass`() = runBlocking<Unit> {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepStart) }) }

        val turn = assertIs<RecoveredTurn.Resumed>(pass().single()).turn

        assertEquals("Done.", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf(key), bank.made)
        assertEquals(emptyList(), pass())
    }

    @Test
    fun `a run that waits and a run that is no turn are not touched`() = runBlocking<Unit> {
        store.saveRun("waits", RunStatus.Waiting, JsonPrimitive("w"), RunSnapshot.NO_VERSION)
        store.saveRun("of-another-job", RunStatus.Running, JsonPrimitive("o"), RunSnapshot.NO_VERSION)
        val before = store.listResumableRuns(limit = 10)

        assertEquals(emptyList(), pass())
        assertEquals(before, store.listResumableRuns(limit = 10))
    }

    @Test
    fun `an answer another instance recorded first is refused and stays`() = runBlocking<Unit> {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }) }
        clock.advance(seconds = 150)
        val write = store.loadRun("case-42")!!.toolWrites().single()
        store.reconcileCompleted(write.runId, write.step, "refunded 6000")

        val second = assertFailsWith<ExecutionConflictException> { store.reconcileCompleted(write.runId, write.step, "refunded twice") }

        assertEquals(ExecutionConflictReason.StepCompleted, second.reason)
        assertEquals("refunded 6000", store.loadRun("case-42")!!.toolWrites().single().content?.text)
    }

    /** What `start` of the live turn came to: its answer or its exception. */
    private fun CoroutineScope.live(model: ChatModel): Deferred<Result<Turn>> = async { runCatching { start(store, model) } }

    /** A model that says in [asked] that round [round] came, and answers it once [go] is done. */
    private fun heldModel(round: Int, asked: CompletableDeferred<Unit>, go: CompletableDeferred<Unit>): FakeModel {
        val script = script()
        return FakeModel { request ->
            if (request.messages.count { it is Message.Assistant } == round) {
                asked.complete(Unit)
                go.await()
            }
            script.complete(request)
        }
    }

    private fun assertAnswered(live: Result<Turn>) = assertEquals("Done.", assertIs<Turn.Completed>(live.getOrThrow()).result.text)

    private fun assertRefused(live: Result<Turn>) {
        assertEquals("KAIT-E126", assertIs<ExecutionConflictException>(live.exceptionOrNull()).code)
    }

    private val unasked = FakeModel { error("the job must not ask its model") }

    @Test
    fun `an instance that waits for its model keeps the run and answers its caller`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val live = live(heldModel(0, asked, go))
        asked.await()

        assertEquals(clock.now.plusSeconds(30), assertIs<RecoveredTurn.StillRunning>(pass(unasked).single()).until)
        go.complete(Unit)

        assertAnswered(live.await())
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `an instance inside its write keeps the run and answers its caller`() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        bank.beforeRefund = {
            entered.complete(Unit)
            go.await()
        }
        val live = live(script())
        entered.await()

        assertIs<RecoveredTurn.StillRunning>(pass(unasked).single())
        go.complete(Unit)

        assertAnswered(live.await())
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `an instance that was suspended for longer than its lease loses the run and writes nothing more`() = runBlocking<Unit> {
        for (round in 0..1) {
            val asked = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            val store = InMemoryExecutionStore(clock = clock)
            bank.made.clear()
            val live = async {
                runCatching {
                    refundAgent(heldModel(round, asked, go), store, bank).start("Refund order-1", Staff("sam"), runId = "case-42", owner = owner)
                }
            }
            asked.await()
            clock.advance(seconds = 30)

            val resumed = finishStoppedTurns(refundAgent(script(), store, bank), store, bank).single()
            go.complete(Unit)

            assertEquals("Done.", assertIs<Turn.Completed>(assertIs<RecoveredTurn.Resumed>(resumed).turn).result.text)
            assertRefused(live.await())
            assertEquals(listOf(key), bank.made, "round $round")
        }
    }

    @Test
    fun `an instance that was suspended inside a read loses the run, and the read runs again`() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        var reads = 0
        fun agent() = createAgent<Staff>(FakeModel.byRound(FakeStep.toolCall("look_up", """{"order":"order-1","cents":1}"""), FakeStep.reply("Found."))) {
            executionStore = store
            tools {
                readTool<Refund>("look_up", "Reads an order.") {
                    if (++reads == 1) {
                        entered.complete(Unit)
                        go.await()
                    }
                    "paid"
                }
            }
        }
        val live = async { runCatching { agent().start("Look", Staff("sam"), runId = "case-42", owner = owner) } }
        entered.await()
        val refused = assertFailsWith<ExecutionConflictException> { agent().resume("case-42", Staff("sam"), owner) }
        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        clock.advance(seconds = 30)

        val resumed = agent().resume("case-42", Staff("sam"), owner)
        go.complete(Unit)

        assertEquals("Found.", assertIs<Turn.Completed>(resumed).result.text)
        assertRefused(live.await())
        assertEquals(2, reads)
    }
}
