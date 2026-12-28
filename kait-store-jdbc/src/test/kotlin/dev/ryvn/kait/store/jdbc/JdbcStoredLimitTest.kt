@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** `limitTotal` over one database: what several processes, a restart and a crash at each stored write leave of the count. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcStoredLimitTest {

    /** A new store over the tables named [tables], as a separate process would open it. */
    protected abstract fun store(tables: String, clock: Clock? = null): JdbcExecutionStore

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @Serializable
    private data class Refund(val order: String, val cents: Long)

    private val owner = TurnOwner(principal = "shop", tenant = "acme")
    private val ran = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        store(MAIN).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun refund(order: String, cents: Long): FakeStep =
        FakeStep.toolCall("refund", buildJsonObject { put("order", order); put("cents", cents) })

    /** A new agent on [store], as another process would build it; with [asks] a person may let a refund go over the limit. */
    private fun agent(
        store: ExecutionStore,
        vararg replies: FakeStep,
        key: String = "refund-cents",
        asks: Boolean = false,
        pay: suspend (key: String) -> String = { ran += it; "refunded" },
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel.byRound(*replies, FakeStep.reply("done"))
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund", "Refund a part of an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                approval = if (!asks) {
                    null
                } else {
                    requireApproval(
                        principal = { _, _ -> "shop" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" }, expiresIn = 1.hours,
                        onlyWhen = { _, _ -> false },
                    )
                },
                limits = listOf(limitTotal(max = 100, key = { _, _ -> key }, amount = { refund, _ -> refund.cents })),
            ) { _, _, key -> pay(key) }
        }
    }

    /** The store of a worker that ran an hour ago, so that a write it left open can be recorded as failed by now. */
    private fun anHourAgo(): JdbcExecutionStore = store(MAIN, Clock.offset(Clock.systemUTC(), Duration.ofHours(-1)))

    /** Waits in [startStep] until [together] is complete, which the last of [arrivals] processes does. */
    private class MeetingStore(
        private val delegate: ExecutionStore,
        private val arrived: AtomicInteger,
        private val together: CompletableDeferred<Unit>,
        private val arrivals: Int,
    ) : ExecutionStore by delegate {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            if (arrived.incrementAndGet() == arrivals) together.complete(Unit)
            withTimeout(30.seconds) { together.await() }
            return delegate.startStep(runId, step, intent, expectedVersion)
        }
    }

    @Test
    fun `of two calls of 60 under a limit of 100 in two processes one runs and one is refused`(): Unit = runBlocking {
        repeat(ROUNDS) { round ->
            val arrived = AtomicInteger()
            val together = CompletableDeferred<Unit>()

            val turns = withContext(Dispatchers.Default) {
                List(2) { process ->
                    async {
                        val order = "$round-$process"
                        agent(MeetingStore(store(MAIN), arrived, together, arrivals = 2), refund(order, 60), key = "round-$round")
                            .start("Refund it", Unit, "run-$order", owner = null)
                    }
                }.map { it.await() }
            }

            val outcomes = turns.map { assertIs<Turn.Completed>(it).result.toolCalls.single().outcome }
            assertEquals(setOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected), outcomes.toSet(), "round $round")
            assertEquals(1, ran.count { it.startsWith("refund:$round-") }, "round $round")
            assertEquals(LimitTotal(used = 60, held = 0), store(MAIN).limitTotal("round-$round"))
        }
    }

    @Test
    fun `an unknown outcome keeps its hold for every process until a person reconciles it either way`(): Unit = runBlocking {
        for ((order, worker) in listOf("a" to store(MAIN), "b" to anHourAgo())) {
            assertFailsWith<ExecutionConflictException> {
                agent(worker, refund(order, 40), pay = { throw IOException("the connection broke") }).start("Refund it", Unit, "run-$order", owner = null)
            }
        }
        assertEquals(LimitTotal(used = 0, held = 80), store(MAIN).limitTotal("refund-cents"))
        val refused = assertIs<Turn.Completed>(agent(store(MAIN), refund("c", 40)).start("Refund it", Unit, "run-c", owner = null))
        assertEquals(ToolCallOutcome.Rejected, refused.result.toolCalls.single().outcome)

        store(MAIN).reconcileCompleted("run-a", StepKey("tool-call:0:0", 0), "refunded")
        assertEquals(LimitTotal(used = 40, held = 40), store(MAIN).limitTotal("refund-cents"))
        store(MAIN).reconcileFailed("run-b", StepKey("tool-call:0:0", 0), "not refunded")
        assertEquals(LimitTotal(used = 40, held = 0), store(MAIN).limitTotal("refund-cents"))

        agent(store(MAIN), refund("d", 40)).start("Refund it", Unit, "run-d", owner = null)
        assertEquals(listOf("refund:d"), ran)
        assertEquals(LimitTotal(used = 80, held = 0), store(MAIN).limitTotal("refund-cents"))
    }

    @Test
    fun `a turn that pauses between two calls counts on in the process that resumes it`(): Unit = runBlocking {
        val replies = arrayOf(refund("a", 60), refund("b", 60), refund("c", 1))
        val paused = assertIs<Turn.AwaitingApproval>(agent(store(MAIN), *replies, asks = true).start("Refund them", Unit, "r1", owner = owner))
        assertEquals(LimitTotal(used = 60, held = 0), store(MAIN).limitTotal("refund-cents"))

        val approve = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "ann")
        val again = agent(store(MAIN), *replies, asks = true).resume("r1", Unit, owner, approve)

        assertEquals(listOf("refund:a", "refund:b"), ran)
        assertEquals(LimitTotal(used = 120, held = 0), store(MAIN).limitTotal("refund-cents"))
        assertTrue("earlier calls took 120" in assertIs<Turn.AwaitingApproval>(again).approvals.single().because!!)
    }

    @Test
    fun `three calls in two processes, one of unknown outcome and one that waits for a person, count once each in either order`(): Unit = runBlocking {
        for (tookEffect in listOf(true, false)) for (approvedFirst in listOf(true, false)) {
            val case = "$tookEffect-$approvedFirst"
            val two = FakeStep.toolCalls(refund("b-$case", 40), refund("c-$case", 40))
            suspend fun total() = store(MAIN).limitTotal(case)
            lateinit var other: Turn
            val counted = mutableListOf<LimitTotal>()

            // The second process works on its two calls while the first one's call is at the outside system.
            val unknown = assertFailsWith<ExecutionConflictException>(case) {
                agent(if (tookEffect) store(MAIN) else anHourAgo(), refund("a-$case", 40), key = case, pay = {
                    counted += total()
                    other = agent(store(MAIN), two, key = case, asks = true).start("Refund them", Unit, "two-$case", owner = owner)
                    counted += total()
                    throw IOException("the connection broke")
                }).start("Refund it", Unit, "one-$case", owner = null)
            }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason, case)
            counted += total()
            assertEquals(List(3) { LimitTotal(used = 0, held = 40) }, counted, "$case: a reply that waits for a person holds nothing")
            val asked = assertIs<Turn.AwaitingApproval>(other, case).approvals.single()
            assertTrue("earlier calls took 80" in asked.because!!, "$case: ${asked.because}")

            suspend fun approve() {
                val approved = ApprovalDecision.approve(asked.approvalId, by = "ann")
                assertIs<Turn.Completed>(agent(store(MAIN), two, key = case, asks = true).resume("two-$case", Unit, owner, approved), case)
            }
            suspend fun reconcile() {
                val step = checkNotNull(unknown.step)
                if (tookEffect) store(MAIN).reconcileCompleted("one-$case", step, "refunded") else store(MAIN).reconcileFailed("one-$case", step, "not refunded")
                assertIs<Turn.Completed>(agent(store(MAIN), refund("a-$case", 40), key = case).resume("one-$case", Unit, owner = null), case)
            }
            if (approvedFirst) {
                approve()
                assertEquals(LimitTotal(used = 80, held = 40), total(), "$case: approved over the limit, beside the hold")
                reconcile()
            } else {
                reconcile()
                assertEquals(LimitTotal(used = if (tookEffect) 40 else 0, held = 0), total(), case)
                approve()
            }

            assertEquals(LimitTotal(used = if (tookEffect) 120 else 80, held = 0), total(), case)
            assertEquals(listOf("refund:b-$case", "refund:c-$case"), ran.filter { it.endsWith(case) }, "$case: the unknown write is never sent again")
        }
    }

    @Test
    fun `no crash at a stored write leaves less counted than what ran`(): Unit = runBlocking {
        val tables = AtomicInteger()
        lateinit var opened: JdbcExecutionStore
        val replies = arrayOf(FakeStep.toolCalls(refund("a", 60), refund("b", 60), refund("c", 30)), refund("d", 10))
        val amounts = mapOf("refund:a" to 60L, "refund:b" to 60L, "refund:c" to 30L, "refund:d" to 10L)
        suspend fun checkCount(process: String, effects: List<String>) {
            val total = opened.limitTotal("refund-cents")
            assertTrue(total.used + total.held >= effects.sumOf { amounts.getValue(it) }, "$process: $total counts less than $effects")
            assertTrue(total.used + total.held <= 100, "$process: $total is over the limit")
            assertEquals(countedIn(opened.loadRun("r1")), total, process)
        }
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> store("${CRASHES}${tables.incrementAndGet()}", clock).also { it.createSchema(); opened = it } },
            run = { agent(store, *replies, pay = { key -> system.act(key, "refunded") }).start("Refund them", Unit, "r1", owner = null) },
            restart = {
                checkCount("after the crash", system.effects)
                recover(replies)
            },
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            checkCount("after the restart", crash.system.effects)
            val total = opened.limitTotal("refund-cents")
            val finished = (crash.returnedAfterRestart.exceptionOrNull() as? ExecutionConflictException)?.reason == ExecutionConflictReason.RunFinished
            if (!finished) assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow())
            assertEquals(LimitTotal(used = crash.system.effects.sumOf { amounts.getValue(it) }, held = 0), total)
        }
        assertTrue(points.size > 20, "only ${points.size} points")
    }

    /** Goes on with run r1 as an application does: a write without an end is recorded as what the outside system says of it. */
    private suspend fun CrashTest.Process.recover(replies: Array<FakeStep>): Turn {
        while (true) {
            val again = agent(store, *replies, pay = { key -> system.act(key, "refunded") })
            try {
                return if (store.loadRun("r1") == null) again.start("Refund them", Unit, "r1", owner = null) else again.resume("r1", Unit, owner = null)
            } catch (e: ExecutionConflictException) {
                val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                val order = if (step.id == "tool-call:1:0") "d" else "abc"[step.id.last().digitToInt()].toString()
                val answer = system.find("refund:$order")
                if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not refunded")
            }
        }
    }

    /** What the steps of [run] say its calls count: the ended ones as used and the started ones as held. */
    private fun countedIn(run: StoredRun?): LimitTotal {
        fun amount(step: StepRecord): Long = step.intent?.jsonObject?.get("limits")?.jsonArray.orEmpty()
            .sumOf { it.jsonObject.getValue("amount").jsonPrimitive.long }
        val steps = run?.steps.orEmpty()
        return LimitTotal(
            used = steps.filterIsInstance<StepRecord.Completed>().sumOf(::amount),
            held = steps.filterIsInstance<StepRecord.Started>().sumOf(::amount),
        )
    }

    protected companion object {
        const val MAIN: String = "main"
        const val CRASHES: String = "crash"
        private const val ROUNDS = 20
    }
}
