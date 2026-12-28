@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What a limit makes of a write that was sent and whose outcome nobody knows. The tool call limit and the budget count it.
 * A limit on an amount is the application's own: `allow` and `onlyWhen` are told nothing of an earlier write.
 */
class WriteInFlightLimitsTest {
    @Serializable
    private data class Refund(val id: String, val cents: Int)

    private val owner = TurnOwner("ana", "acme")
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)

    /** The refunds that were sent, and those the payment system shows; a sent one that is not shown is in flight. */
    private val sent = CopyOnWriteArrayList<String>()
    private val shown = ConcurrentHashMap<String, Int>()

    /** What a refund does after it was sent; the first one loses its answer, unless a test says otherwise. */
    @Volatile
    private var answer: suspend (Refund) -> Unit = { if (it.id == "r1") throw IOException("The answer was lost.") }

    private fun refund(id: String, cents: Int = 60) = ToolCall("c-$id", "refund", buildJsonObject { put("id", id); put("cents", cents) })

    /**
     * Asks for one of [asks] after the other, the first [together] in one reply, then answers; each model call uses 100
     * tokens. A person decides the refunds [onlyWhen] is true for; without it the tool has no approval.
     */
    private fun desk(
        asks: List<ToolCall>,
        use: List<AgentMiddleware<Unit>> = emptyList(),
        allow: suspend (Refund) -> Boolean = { true },
        together: Int = 1,
        onlyWhen: ((Refund) -> Boolean)? = null,
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            val answered = request.messages.count { it is Message.ToolOutput }
            val next = asks.drop(answered).take(if (answered == 0) together else 1)
            ModelResponse(Message.Assistant(if (next.isEmpty()) "done" else "", next), Usage(90, 10))
        }
        executionStore = store
        maxRetries = 0
        middleware { use.forEach(::use) }
        tools {
            val mayRefund: suspend (Refund, Unit) -> ToolDecision =
                { it, _ -> if (allow(it)) ToolDecision.Allow else ToolDecision.Deny("over the limit") }
            val key = { it: Refund, _: Unit -> "refund:${it.id}" }
            val send: suspend (Refund, Unit, String) -> String = { it, _, _ ->
                sent += it.id
                answer(it)
                shown[it.id] = it.cents
                "refunded"
            }
            if (onlyWhen == null) {
                writeTool<Refund>("refund", "Refunds an order line.", allow = mayRefund, idempotencyKey = key, handler = send)
            } else {
                writeTool<Refund>(
                    "refund", "Refunds an order line.", allow = mayRefund, idempotencyKey = key,
                    approval = requireApproval(
                        principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                        approvers = { _, by -> by == "manager" }, expiresIn = 30.minutes,
                    ) { it, _ -> onlyWhen(it) },
                    handler = send,
                )
            }
        }
    }

    private suspend fun startOver(agent: Agent<Unit>, runId: String): Throwable? =
        runCatching { agent.start("Refund", Unit, runId, owner = owner) }.exceptionOrNull()

    private fun assertUnknown(stopped: Throwable?) =
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(stopped, "$stopped").reason)

    /** Runs [turn] and stops its process while the refund of [id] is in flight. */
    private suspend fun stopping(id: String, turn: suspend () -> Unit) = coroutineScope {
        lateinit var process: Job
        answer = { if (it.id == id) { process.cancel(); awaitCancellation() } }
        process = launch(start = CoroutineStart.LAZY) { turn() }
        process.join()
        answer = {}
    }

    private suspend fun stopDuring(id: String, agent: Agent<Unit>, runId: String = "r1") =
        stopping(id) { agent.start("Refund", Unit, runId, owner = owner) }

    private fun step(modelStep: Int) = StepKey("tool-call:$modelStep:0", 0)

    // An amount: not promised.

    @Test
    fun `onlyWhen over the amount of a call lets a second write of the run through while the first is in flight`() = runBlocking<Unit> {
        assertUnknown(startOver(desk(listOf(refund("r1"), refund("r2")), onlyWhen = { it.cents > 100 }), "r1"))

        assertEquals(listOf("r1", "r2"), sent)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
    }

    @Test
    fun `onlyWhen over the total the other system shows misses a write in flight, of the same run and of another`() = runBlocking<Unit> {
        val overTotal = { it: Refund -> shown.values.sum() + it.cents > 100 }
        assertUnknown(startOver(desk(listOf(refund("r1"), refund("r2")), onlyWhen = overTotal), "same"))
        assertEquals(listOf("r1", "r2"), sent)

        sent.clear()
        shown.clear()
        assertUnknown(startOver(desk(listOf(refund("r1")), onlyWhen = overTotal), "first"))
        assertEquals(null, startOver(desk(listOf(refund("r2")), onlyWhen = overTotal), "second"))
        assertEquals(listOf("r1", "r2"), sent)
        assertTrue(listOf("same", "first", "second").all { store.loadRun(it)!!.approvals.isEmpty() })
    }

    @Test
    fun `an allow check over the total the other system shows misses a write in flight too`() = runBlocking<Unit> {
        assertUnknown(startOver(desk(listOf(refund("r1"), refund("r2")), allow = { shown.values.sum() + it.cents <= 100 }), "r1"))

        assertEquals(listOf("r1", "r2"), sent)
    }

    @Test
    fun `an application that notes each amount before it sends the write holds the limit over a write in flight`() = runBlocking<Unit> {
        val noted = ConcurrentHashMap<String, Int>()
        val overNoted = { it: Refund -> (noted - it.id).values.sum() + it.cents > 100 }
        answer = { noted[it.id] = it.cents; if (it.id == "r1") throw IOException("The answer was lost.") }

        assertUnknown(startOver(desk(listOf(refund("r1")), onlyWhen = overNoted), "first"))
        val second = desk(listOf(refund("r2")), onlyWhen = overNoted).start("Refund", Unit, "second", owner = owner)

        assertIs<Turn.AwaitingApproval>(second)
        assertEquals(listOf("r1"), sent)
    }

    // The number of calls of one run: promised.

    @Test
    fun `the tool call limit counts a write in flight in the call that sent it`() = runBlocking<Unit> {
        val asks = listOf(refund("r1"), refund("r2"))

        assertFailsWith<LimitExceededException> { desk(asks, listOf(toolCallLimitMiddleware(1))).invoke("Refund", Unit) }
        assertEquals(listOf("r1"), sent)

        sent.clear()
        startOver(desk(asks, listOf(toolCallLimitMiddleware(1))), "r1")
        assertEquals(listOf("r1"), sent)
    }

    @Test
    fun `the tool call limit is for one run, so a write in flight in another run does not count`() = runBlocking<Unit> {
        val limit = toolCallLimitMiddleware<Unit>(1)
        assertUnknown(startOver(desk(listOf(refund("r1")), listOf(limit)), "first"))
        assertEquals(null, startOver(desk(listOf(refund("r2")), listOf(limit)), "second"))

        assertEquals(listOf("r1", "r2"), sent)
    }

    @Test
    fun `the tool call limit counts a write that was in flight when the process stopped, once it is reconciled`() = runBlocking<Unit> {
        for (landed in listOf(true, false)) {
            sent.clear()
            val runId = "landed-$landed"
            fun agent() = desk(listOf(refund("r1"), refund("r2")), listOf(toolCallLimitMiddleware(1)))
            stopDuring("r1", agent(), runId)
            clock.passWriteLeases()
            if (landed) store.reconcileCompleted(runId, step(0), "refunded") else store.reconcileFailed(runId, step(0), "not refunded")

            val resumed = runCatching { agent().resume(runId, Unit, owner) }.exceptionOrNull()

            assertEquals(listOf("r1"), sent, "$runId: a second refund was sent under a limit of one tool call")
            assertIs<LimitExceededException>(resumed, "$runId: $resumed")
        }
    }

    @Test
    fun `the tool call limit counts a write in flight after which the model had only answered`() = runBlocking<Unit> {
        val limit = listOf(toolCallLimitMiddleware<Unit>(1))
        assertUnknown(startOver(desk(listOf(refund("r1")), limit), "r1"))
        clock.passWriteLeases()
        store.reconcileCompleted("r1", step(0), "refunded")

        val resumed = runCatching { desk(listOf(refund("r1"), refund("r2")), limit).resume("r1", Unit, owner) }.exceptionOrNull()

        assertEquals(listOf("r1"), sent)
        assertIs<LimitExceededException>(resumed, "$resumed")
    }

    @Test
    fun `the tool call limit counts the writes before one in flight and that one, each once`() = runBlocking<Unit> {
        fun agent() = desk(listOf(refund("r1"), refund("r2"), refund("r3"), refund("r4")), listOf(toolCallLimitMiddleware(3)))
        stopDuring("r2", agent())
        clock.passWriteLeases()
        store.reconcileCompleted("r1", step(1), "refunded")

        val resumed = runCatching { agent().resume("r1", Unit, owner) }.exceptionOrNull()

        assertEquals(listOf("r1", "r2", "r3"), sent)
        assertIs<LimitExceededException>(resumed, "$resumed")
    }

    @Test
    fun `the tool call limit counts a write in flight that the turn went on after`() = runBlocking<Unit> {
        fun agent() = desk(listOf(refund("r1"), refund("r2"), refund("r3")), listOf(toolCallLimitMiddleware(2)))
        startOver(agent(), "r1")
        clock.passWriteLeases()
        store.reconcileCompleted("r1", step(0), "refunded")

        val resumed = runCatching { agent().resume("r1", Unit, owner) }.exceptionOrNull()

        assertEquals(listOf("r1", "r2"), sent)
        assertIs<LimitExceededException>(resumed, "$resumed")
    }

    @Test
    fun `the tool call limit counts an approved write that was in flight, and not a rejected one`() = runBlocking<Unit> {
        val asks = listOf(refund("r1", 200), refund("r2"))
        for (approved in listOf(true, false)) {
            sent.clear()
            val runId = "approved-$approved"
            fun agent() = desk(asks, listOf(toolCallLimitMiddleware(1)), onlyWhen = { it.cents > 100 })
            val id = assertIs<Turn.AwaitingApproval>(agent().start("Refund", Unit, runId, owner = owner)).approvals.single().approvalId
            if (approved) {
                stopping("r1") { agent().resume(runId, Unit, owner, ApprovalDecision.approve(id, "manager")) }
                clock.passWriteLeases()
                store.reconcileCompleted(runId, step(0), "refunded")
                assertIs<LimitExceededException>(runCatching { agent().resume(runId, Unit, owner) }.exceptionOrNull())
            } else {
                agent().resume(runId, Unit, owner, ApprovalDecision.reject(id, "manager", "no"))
            }

            assertEquals(listOf(if (approved) "r1" else "r2"), sent, runId)
        }
    }

    @Test
    fun `a rejection read back beside a write in flight does not count against the tool call limit`() = runBlocking<Unit> {
        fun agent() = desk(
            listOf(refund("r1", 200), refund("r2"), refund("r3"), refund("r4")), listOf(toolCallLimitMiddleware(2)), together = 2,
            onlyWhen = { it.cents > 100 },
        )
        val id = assertIs<Turn.AwaitingApproval>(agent().start("Refund", Unit, "r1", owner = owner)).approvals.single().approvalId
        stopping("r2") { agent().resume("r1", Unit, owner, ApprovalDecision.reject(id, "manager", "no")) }
        clock.passWriteLeases()
        store.reconcileCompleted("r1", StepKey("tool-call:0:1", 0), "refunded")

        assertFailsWith<LimitExceededException> { agent().resume("r1", Unit, owner) }
        assertEquals(listOf("r2", "r3"), sent)
    }

    // Tokens and cost: promised, and blind to what a write is worth.

    @Test
    fun `a token budget keeps what the turn spent before a write in flight over the resume`() = runBlocking<Unit> {
        fun agent() = desk(listOf(refund("r1"), refund("r2")), listOf(budgetMiddleware(maxTokens = 150)))
        stopDuring("r1", agent())
        clock.passWriteLeases()
        store.reconcileCompleted("r1", step(0), "refunded")

        assertFailsWith<BudgetExceededException> { agent().resume("r1", Unit, owner) }
        assertEquals(listOf("r1"), sent)
    }

    @Test
    fun `a token budget counts no write, so a second one is sent while the first is in flight`() = runBlocking<Unit> {
        assertUnknown(startOver(desk(listOf(refund("r1"), refund("r2")), listOf(budgetMiddleware(maxTokens = 1_000))), "r1"))

        assertEquals(listOf("r1", "r2"), sent)
    }
}
