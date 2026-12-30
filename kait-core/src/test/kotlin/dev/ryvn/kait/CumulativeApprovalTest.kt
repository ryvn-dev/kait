@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** `requireApproval(because, onlyWhen)` over a whole turn: which calls count, from when, and what the approver reads. */
class CumulativeApprovalTest {
    @Serializable
    private data class Refund(val order: String, val amount: Int)

    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val alice = Customer("alice")
    private val ran = CopyOnWriteArrayList<Int>()

    /** Each question to the rule: the earlier amounts, and then the call's own. */
    private val asked = CopyOnWriteArrayList<List<Int>>()

    @Volatile
    private var rule: suspend (Int, List<Int>) -> Boolean = { amount, earlier -> earlier.sum() + amount > 100 }

    @Volatile
    private var because: (Int, List<Int>) -> String = { amount, earlier -> "${earlier.sum() + amount} in total" }

    @Volatile
    private var allow: (Int) -> ToolDecision = { ToolDecision.Allow }

    @Volatile
    private var handler: suspend (Int) -> String = { "refunded $it" }

    private fun ToolsBuilder<Customer>.refundRule(): ToolApproval<Refund, Customer> = requireApproval(
        principal = { _, customer -> customer.principal },
        tenant = { _, _ -> "acme" },
        domainVersion = { refund, _ -> refund.order },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = 30.minutes,
        editable = true,
        because = { refund, earlier -> because(refund.amount, earlier.map { it.amount }) },
        onlyWhen = { refund, _, earlier ->
            val before = earlier.map { it.amount }
            asked += before + refund.amount
            rule(refund.amount, before)
        },
    )

    /** A new agent over [store], as another process would build it. */
    private fun agent(
        script: TurnScript,
        middleware: AgentMiddleware<Customer>? = null,
        timeout: Duration? = 120.seconds,
    ): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = store
        this.timeout = timeout
        middleware?.let { middleware { use(it) } }
        tools {
            writeTool<Refund>(
                "refund", "Refund an order",
                allow = { refund, _ -> allow(refund.amount) },
                idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.amount}" },
                approval = refundRule(),
            ) { refund, _, _ -> handler(refund.amount).also { ran += refund.amount } }
            writeTool<Refund>(
                "credit", "Credit an account",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "credit:${refund.order}" },
            ) { refund, _, _ -> "credited ${refund.amount}" }
        }
    }

    private fun refund(id: String, amount: Int, tool: String = "refund"): ToolCall =
        ToolCall(id, tool, arguments(id, amount))

    private fun arguments(order: String, amount: Int): JsonObject = buildJsonObject { put("order", order); put("amount", amount) }

    private suspend fun start(script: TurnScript, agent: Agent<Customer> = agent(script)): Turn =
        agent.start("Refund them", alice, "r1", owner = aliceOwner)

    private suspend fun resume(script: TurnScript, vararg decisions: ApprovalDecision): Turn =
        agent(script).resume("r1", alice, aliceOwner, *decisions)

    private fun waiting(turn: Turn): List<PendingApproval> = assertIs<Turn.AwaitingApproval>(turn).approvals

    private fun approve(approval: PendingApproval, amount: Int? = null): ApprovalDecision =
        if (amount == null) {
            ApprovalDecision.approve(approval.approvalId, by = "manager-bob")
        } else {
            ApprovalDecision.approve(approval.approvalId, by = "manager-bob", arguments(approval.toolCallId, amount))
        }

    private fun reject(approval: PendingApproval): ApprovalDecision =
        ApprovalDecision.reject(approval.approvalId, by = "manager-bob", message = "no")

    private fun outputs(turn: Turn): List<String> =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    @Test
    fun `an amount split over two calls of one reply waits for a person`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))

        val pending = waiting(start(script)).single()

        assertEquals("b", pending.toolCallId)
        assertEquals("120 in total", pending.because)
        assertEquals(emptyList(), ran, "a write ran while its step waited for a person")
        assertEquals(listOf(pending), agent(script).pendingApprovals("r1", aliceOwner))
        assertIs<Turn.Completed>(resume(script, approve(pending)))
        assertEquals(listOf(60, 60), ran)
    }

    @Test
    fun `an amount split over two replies waits for a person`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60)), calls(refund("b", 40)), calls(refund("c", 1)))

        val pending = waiting(start(script)).single()

        assertEquals("c", pending.toolCallId)
        assertEquals("101 in total", pending.because)
        assertEquals(listOf(60, 40), ran)
        assertEquals(listOf(listOf(60), listOf(60, 40), listOf(60, 40, 1)), asked)
    }

    @Test
    fun `an amount split over a restart waits for a person`() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val stops = object : AgentMiddleware<Customer> {
            override suspend fun beforeModel(state: AgentState, context: Customer): AgentState {
                if (state.step == 1) {
                    reached.complete(Unit)
                    awaitCancellation()
                }
                return state
            }
        }
        val script = TurnScript(calls(refund("a", 60)), calls(refund("b", 60)))
        val first = async { start(script, agent(script, stops)) }
        reached.await()
        first.cancelAndJoin()
        assertEquals(listOf(60), ran)

        val pending = waiting(resume(script)).single()

        assertEquals("120 in total", pending.because)
        assertEquals(listOf(60), ran)
    }

    @Test
    fun `an approver's lower amount is the one that counts`() = runBlocking {
        val script = TurnScript(calls(refund("a", 150)), calls(refund("b", 60)))
        val pending = waiting(start(script)).single()
        assertEquals("150 in total", pending.because)

        assertIs<Turn.Completed>(resume(script, approve(pending, amount = 30)))

        assertEquals(listOf(30, 60), ran)
        assertEquals(listOf(30, 60), asked.last())
    }

    @Test
    fun `an approver who raises an amount makes a later call of the reply wait, which ran nothing yet`() = runBlocking {
        rule = { amount, earlier -> amount > 100 || earlier.sum() + amount > 200 }
        val script = TurnScript(calls(refund("a", 150), refund("b", 20)))
        val first = waiting(start(script)).single()
        assertEquals("a", first.toolCallId)

        val second = waiting(resume(script, approve(first, amount = 190))).single()

        assertEquals("b", second.toolCallId)
        assertEquals("210 in total", second.because)
        assertEquals(emptyList(), ran)
        // Another process reads the same, whatever the rule would say by then.
        rule = { _, _ -> false }
        assertEquals(listOf("b"), waiting(resume(script)).map { it.toolCallId })
        assertIs<Turn.Completed>(resume(script, approve(second)))
        assertEquals(listOf(190, 20), ran)
    }

    @Test
    fun `an approval given for a later call stays valid when an approver raises an earlier amount`() = runBlocking {
        val script = TurnScript(calls(refund("a", 150), refund("b", 60)))
        val (first, second) = waiting(start(script))
        assertEquals("210 in total", second.because)
        assertEquals(listOf(first.approvalId), agent(script).decide("r1", aliceOwner, approve(second)).map { it.approvalId })

        val turn = resume(script, approve(first, amount = 190))

        assertIs<Turn.Completed>(turn)
        assertEquals(listOf(190, 60), ran)
        assertEquals(listOf(first.approvalId, second.approvalId), store.loadRun("r1")!!.approvals.map { it.approvalId })
    }

    @Test
    fun `a rule asked again on a resume never takes a person away`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))
        val pending = waiting(start(script)).single()

        rule = { _, _ -> false }

        assertEquals(listOf(pending), waiting(resume(script)))
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a write with an unknown outcome keeps its amount until it is reconciled`() = runBlocking {
        handler = { throw IOException("the connection dropped") }
        val script = TurnScript(calls(refund("a", 60)), calls(refund("b", 60)), calls(refund("c", 40)))

        val pending = waiting(start(script)).single()

        assertEquals("120 in total", pending.because)
        clock.passWriteLeases()
        store.reconcileFailed("r1", StepKey("tool-call:0:0", 0), "no refund was made")
        assertEquals("60 in total", agent(script).pendingApprovals("r1", aliceOwner).single().because)
        handler = { "refunded $it" }
        assertIs<Turn.Completed>(resume(script, approve(pending)))
        assertEquals(listOf(60, 40), ran)
    }

    @Test
    fun `a write reconciled as done keeps its amount`() = runBlocking {
        handler = { throw IOException("the connection dropped") }
        val script = TurnScript(calls(refund("a", 60)), calls(refund("b", 60)))
        waiting(start(script))

        store.reconcileCompleted("r1", StepKey("tool-call:0:0", 0), "refunded 60")

        assertEquals("120 in total", agent(script).pendingApprovals("r1", aliceOwner).single().because)
    }

    @Test
    fun `a write that failed gives its amount back`() = runBlocking {
        handler = { if (it == 61) throw ToolException("refund", "the order is closed") else "refunded $it" }
        val script = TurnScript(calls(refund("a", 61)), calls(refund("b", 60)))

        assertIs<Turn.Completed>(start(script))

        assertEquals(listOf(60), ran)
        assertEquals(listOf(listOf(61), listOf(60)), asked)
    }

    @Test
    fun `a call the tool's own check refuses never counts`() = runBlocking {
        allow = { if (it == 90) ToolDecision.Deny("not this order") else ToolDecision.Allow }
        val script = TurnScript(calls(refund("a", 90), refund("b", 60)), calls(refund("c", 30)))

        assertIs<Turn.Completed>(start(script))

        assertEquals(listOf(60, 30), ran)
    }

    @Test
    fun `a call whose arguments do not parse never counts`() = runBlocking {
        val broken = ToolCall("a", "refund", JsonObject(emptyMap()), argumentsError = "not JSON")
        val script = TurnScript(calls(broken, refund("b", 60)))

        assertIs<Turn.Completed>(start(script))

        assertEquals(listOf(listOf(60)), asked)
    }

    @Test
    fun `a rejected or expired call gives its amount back, and the calls after it still wait`() = runBlocking {
        val script = TurnScript(calls(refund("a", 150), refund("b", 60)), calls(refund("c", 30)))
        val (first, second) = waiting(start(script))
        assertEquals(listOf("150 in total", "210 in total"), listOf(first.because, second.because))

        val left = agent(script).decide("r1", aliceOwner, reject(first)).single()

        assertEquals("b", left.toolCallId)
        assertEquals("60 in total", left.because)
        assertIs<Turn.Completed>(resume(script, approve(second)))
        assertEquals(listOf(60, 30), ran)

        val again = TurnScript(calls(refund("a", 150), refund("b", 60)), calls(refund("c", 101)))
        waiting(agent(again).start("Refund them", alice, "r2", owner = aliceOwner))
        clock.set(at("10:31"))
        val later = waiting(agent(again).resume("r2", alice, aliceOwner)).single()
        assertEquals("101 in total", later.because, "an expired call kept its amount")
    }

    @Test
    fun `a resume where the tool now refuses runs neither the let through nor the approved call`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))
        val pending = waiting(start(script)).single()

        allow = { ToolDecision.Deny("the account was closed") }
        val done = resume(script, approve(pending))

        assertEquals(emptyList(), ran)
        assertEquals(2, outputs(done).count { "the account was closed" in it })
    }

    @Test
    fun `neither another tool nor another turn counts`() = runBlocking {
        val script = TurnScript(calls(refund("x", 90, tool = "credit"), refund("a", 60)), calls(refund("b", 40)))

        assertIs<Turn.Completed>(start(script))
        assertEquals(listOf(listOf(60), listOf(60, 40)), asked)

        val next = TurnScript(calls(refund("a", 60)))
        assertIs<Turn.Completed>(agent(next).start("One more", alice, "r2", owner = aliceOwner))
        assertEquals(listOf(60), asked.last())
    }

    @Test
    fun `a history that no longer has an earlier call's arguments asks a person and says so`() = runBlocking {
        val shortens = object : AgentMiddleware<Customer> {
            override suspend fun beforeModel(state: AgentState, context: Customer): AgentState =
                if (state.step == 0) state else state.withMessages(listOf(Message.User("The customer wants refunds.")))
        }
        val script = TurnScript(calls(refund("a", 1)), calls(refund("b", 1)))

        val pending = waiting(start(script, agent(script, shortens))).single()

        assertEquals("b", pending.toolCallId)
        assertTrue("the total is not known" in pending.because!!, pending.because)
        assertEquals(listOf(listOf(1)), asked, "the rule was asked with a total nobody knows")
        assertEquals(listOf(pending), agent(script).pendingApprovals("r1", aliceOwner))
    }

    @Test
    fun `a because that throws or is blank still tells the approver something`() = runBlocking {
        because = { _, _ -> throw IllegalStateException("no currency") }
        val script = TurnScript(calls(refund("a", 101)))

        val pending = waiting(start(script)).single()

        assertTrue("its reason could not be told" in pending.because!!, pending.because)
        because = { _, _ -> " " }
        assertEquals(pending.because, agent(script).pendingApprovals("r1", aliceOwner).single().because)
    }

    @Test
    fun `a rule that throws or runs into its own time limit asks a person`() = runTest {
        rule = { amount, _ -> if (amount == 1) throw IOException("the limit service is down") else withTimeout(1.seconds) { awaitCancellation() } }
        val script = TurnScript(calls(refund("a", 1), refund("b", 2)))

        assertEquals(listOf("1 in total", "3 in total"), waiting(start(script)).map { it.because })
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a cancellation while the rule waits runs nothing, and the turn goes on later`() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        rule = { _, _ -> reached.complete(Unit); awaitCancellation() }
        val script = TurnScript(calls(refund("a", 60)), calls(refund("a", 60)))
        val first = async { start(script) }
        reached.await()
        first.cancelAndJoin()

        assertEquals(emptyList(), ran)
        assertEquals(emptyList(), store.loadRun("r1")!!.approvals)
        rule = { _, _ -> false }
        assertIs<Turn.Completed>(resume(script))
        assertEquals(listOf(60), ran)
    }

    @Test
    fun `the run's timeout while the rule waits runs nothing, and the turn goes on later`() = runBlocking {
        rule = { _, _ -> awaitCancellation() }
        val script = TurnScript(calls(refund("a", 60)), calls(refund("a", 60)))

        assertFailsWith<KaitTimeoutException> { start(script, agent(script, timeout = 200.milliseconds)) }

        assertEquals(emptyList(), ran)
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
        rule = { _, _ -> false }
        assertIs<Turn.Completed>(resume(script))
        assertEquals(listOf(60), ran)
    }

    @Test
    fun `a cancellation while the rule is asked again on a resume leaves the pause as it was`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60), refund("b", 60)))
        val pending = waiting(start(script)).single()
        val before = store.loadRun("r1")!!.run
        val reached = CompletableDeferred<Unit>()
        rule = { _, _ -> reached.complete(Unit); awaitCancellation() }

        val resumed = async { resume(script) }
        reached.await()
        resumed.cancelAndJoin()

        assertEquals(before.state, store.loadRun("r1")!!.run.state)
        assertEquals(emptyList(), ran)
        rule = { amount, earlier -> earlier.sum() + amount > 100 }
        assertIs<Turn.Completed>(resume(script, approve(pending)))
        assertEquals(listOf(60, 60), ran)
    }

    @Test
    fun `an external tool's rule counts its arguments as they came`() = runBlocking {
        val script = TurnScript(calls(refund("a", 60, tool = "pay"), refund("b", 60, tool = "pay")))
        val agent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            tools {
                externalTool(
                    name = "pay", description = "Pay", parameters = buildJsonObject { put("type", "object") },
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> input.getValue("order").jsonPrimitive.content },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, _ -> true }, expiresIn = 30.minutes,
                        because = { input, earlier -> "${(earlier + input).sumOf { it.getValue("amount").jsonPrimitive.int }} in total" },
                        onlyWhen = { input, _, earlier -> (earlier + input).sumOf { it.getValue("amount").jsonPrimitive.int } > 100 },
                    ),
                ) { _, _, _ -> "paid" }
            }
        }

        val pending = waiting(agent.start("Pay", alice, "r1", owner = aliceOwner)).single()

        assertEquals("b" to "120 in total", pending.toolCallId to pending.because)
    }

    @Test
    fun `a child agent's approval shows its reason in the parent's turn`() = runBlocking {
        val child = agent(TurnScript(calls(refund("a", 60), refund("b", 60))))
        val script = TurnScript(calls(delegate("p1", "desk", "refund them")))
        val parent = createAgent<Customer> {
            model = script.model()
            executionStore = store
            childAgent("desk", child, "Refunds orders") { _, _ -> ToolDecision.Allow }
        }

        val pending = waiting(parent.start("Refund them", alice, "r1", owner = aliceOwner)).single()

        assertEquals("120 in total", pending.because)
        assertEquals(listOf(pending), parent.pendingApprovals("r1", aliceOwner))
        assertEquals(listOf(pending.because), parent.pendingApprovalsFor("r1", pending.approvalId, "manager-bob").map { it.because })
    }

    @Test
    fun `a tool without a because shows none`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val desk = TurnDesk()

        assertNull(waiting(desk.agent(script.model(), store).start("Book it", alice, "r1", owner = aliceOwner)).single().because)
    }
}
