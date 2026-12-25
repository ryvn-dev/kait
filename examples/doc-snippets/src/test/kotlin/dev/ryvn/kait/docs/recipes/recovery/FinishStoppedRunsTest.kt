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
import dev.ryvn.kait.core.createAgent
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
import kotlin.time.Duration

/** Runs the program of `docs/recipes/finish-stopped-runs.md`, and what the page says of a run that was not stopped. */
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
        var beforeRefund: suspend () -> Unit = {}

        override suspend fun refund(order: String, cents: Long, key: String): String {
            beforeRefund()
            made += key
            return "refunded $cents"
        }

        override suspend fun find(key: String): String? = "refunded 6000".takeIf { key in made }
    }

    private inner class CaseTable : Cases {
        val lastCall = mutableMapOf("case-42" to clock.now)

        override suspend fun claim(runId: String, idleFor: Duration): String? {
            val last = lastCall[runId] ?: return null
            if (last >= clock.now.minusMillis(idleFor.inWholeMilliseconds)) return null
            lastCall[runId] = clock.now
            return "sam"
        }
    }

    private val clock = MovableClock(Instant.parse("2027-03-01T09:00:00Z"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val bank = FakeBank()
    private val cases = CaseTable()
    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val key = "refund:order-1:6000"

    private fun script() = FakeModel.byRound(FakeStep.toolCall("refund", """{"order":"order-1","cents":6000}"""), FakeStep.reply("Done."))

    private suspend fun start(store: ExecutionStore, model: ChatModel = script()) =
        refundAgent(model, store, bank).start("Refund order-1", Staff("sam"), runId = "case-42", owner = owner)

    private fun job(model: ChatModel) = StoppedRuns(refundAgent(model, store, bank), store, cases, bank)

    private fun FakeModel.toolAnswer(): Message.ToolOutput = requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    private suspend fun status() = store.loadRun("case-42")?.run?.status

    @Test
    fun `a refund that was made before the stop is recorded, not made again`() = runBlocking {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }) }
        val model = script()

        assertEquals(emptyMap(), job(model).finishAll())
        assertEquals(RunStatus.Running, status(), "too early to take the run")

        clock.advance(seconds = 301)
        assertEquals(emptyMap(), job(model).finishAll())
        assertEquals(RunStatus.Finished, status())
        assertEquals("refunded 6000", model.toolAnswer().text)
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a refund that never reached the bank is recorded as failed, and the model reads that`() = runBlocking {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAfter(StorePoint.StepStart) }) }
        val model = script()

        clock.advance(seconds = 301)
        assertEquals(emptyMap(), job(model).finishAll())

        assertEquals(RunStatus.Finished, status())
        assertEquals(true, model.toolAnswer().isError)
        assertEquals(emptyList(), bank.made)
    }

    @Test
    fun `a run that stopped before its refund makes it once`() = runBlocking {
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepStart) }) }

        clock.advance(seconds = 301)
        assertEquals(emptyMap(), job(script()).finishAll())

        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a run whose write is still under its lease is left for a later pass`() = runBlocking {
        val slow = script()
        val late = FakeModel { request ->
            clock.advance(seconds = 180)
            slow.complete(request)
        }
        assertFailsWith<ProcessStopped> { start(FaultyStore(store).apply { stopAt(StorePoint.StepEnd) }, late) }

        clock.advance(seconds = 121)
        val left = job(script()).finishAll()
        assertEquals(ExecutionConflictReason.StepRunning, assertIs<ExecutionConflictException>(left["case-42"]).reason)

        clock.advance(seconds = 301)
        assertEquals(emptyMap(), job(script()).finishAll())
        assertEquals(RunStatus.Finished, status())
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a run that waits and a run the table does not have are not touched`() = runBlocking {
        cases.lastCall["waits"] = clock.now
        store.saveRun("waits", RunStatus.Waiting, JsonPrimitive("w"), RunSnapshot.NO_VERSION)
        store.saveRun("of-another-job", RunStatus.Running, JsonPrimitive("o"), RunSnapshot.NO_VERSION)
        val before = store.listResumableRuns(limit = 10)

        clock.advance(seconds = 301)

        assertEquals(emptyMap(), job(script()).finishAll())
        assertEquals(before, store.listResumableRuns(limit = 10))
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

    private fun assertRefused(live: Result<Turn>) {
        assertEquals("KAIT-E126", assertIs<ExecutionConflictException>(live.exceptionOrNull()).code)
    }

    @Test
    fun `a live turn that waits for its model loses the run to the one that resumes it`() = runBlocking {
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

            val resumed = refundAgent(script(), store, bank).resume("case-42", Staff("sam"), owner)
            go.complete(Unit)

            assertEquals("Done.", assertIs<Turn.Completed>(resumed).result.text)
            assertRefused(live.await())
            assertEquals(listOf(key), bank.made, "round $round")
        }
    }

    @Test
    fun `a live turn is refused at its next change also while the one that resumed it still works`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val live = live(heldModel(0, asked, go))
        asked.await()
        val askedAgain = CompletableDeferred<Unit>()
        val goAgain = CompletableDeferred<Unit>()
        val agent = refundAgent(heldModel(0, askedAgain, goAgain), store, bank)
        val resumed = async { agent.resume("case-42", Staff("sam"), owner) }
        askedAgain.await()

        go.complete(Unit)
        assertRefused(live.await())
        assertEquals(emptyList(), bank.made)

        goAgain.complete(Unit)
        assertIs<Turn.Completed>(resumed.await())
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a live turn inside its write keeps the run, and the one that resumes it is refused`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        bank.beforeRefund = {
            entered.complete(Unit)
            go.await()
        }
        val live = live(script())
        entered.await()

        val refused = assertFailsWith<ExecutionConflictException> { refundAgent(script(), store, bank).resume("case-42", Staff("sam"), owner) }
        go.complete(Unit)

        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertEquals("Done.", assertIs<Turn.Completed>(live.await().getOrThrow()).result.text)
        assertEquals(listOf(key), bank.made)
    }

    @Test
    fun `a live turn inside a read loses the run, and the read runs again`() = runBlocking {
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

        val resumed = agent().resume("case-42", Staff("sam"), owner)
        go.complete(Unit)

        assertEquals("Found.", assertIs<Turn.Completed>(resumed).result.text)
        assertRefused(live.await())
        assertEquals(2, reads)
    }
}
