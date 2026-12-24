@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a child run spends counts against every run above it while it runs, once, and is never given back. */
class ChildAgentLimitsTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val shop = Shop()
    private val store = InMemoryExecutionStore()

    @Test
    fun `a child stops at the attempt its parent has no room for, before it is sent`() = runBlocking {
        var childEnd: RunEnd? = null
        val ending = object : AgentMiddleware<Customer> {
            override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Customer): AgentState = state.also { childEnd = end }
        }
        val parent = shop.parent(store, shop.child(store) { middleware { use(ending) } }) { maxProviderAttempts = 2 }

        val stopped = assertFailsWith<LimitExceededException> { parent.start("Reserve", alice, "r1", owner = aliceOwner) }

        assertTrue(
            stopped.message!!.startsWith(
                "KAIT-E102: Run 'r1' reached its limit of 2 provider attempts (maxProviderAttempts, retries and child " +
                    "agents included), so the model was not asked again. ",
            ),
            stopped.message,
        )
        val childError = assertIs<RunEnd.Failed>(childEnd).error.message!!
        assertTrue(
            childError.startsWith(
                "KAIT-E102: Run 'r1', which handed work to a child agent, reached its limit of 2 provider attempts " +
                    "(maxProviderAttempts, child runs and retries included), so the child's model was not asked again. ",
            ),
            childError,
        )
        assertEquals(1, shop.parentRequests.get())
        assertEquals(1, shop.childRequests.get(), "the child sent an attempt its parent had no room for")
        assertEquals(listOf("lamp"), shop.reserved)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status)
    }

    @Test
    fun `by default a parent whose child never stops calling tools is stopped at 64 requests in total`() = runBlocking {
        val childModel = FakeModel { request ->
            calls(ToolCall("c${request.messages.size}", "search_hotels", buildJsonObject { put("city", "Oslo") }))
        }
        val endless = createAgent<Customer> {
            model = childModel
            executionStore = store
            tools { readTool<HotelSearch>("search_hotels", "Find hotels") { _ -> "none" } }
        }
        val parentModel = FakeModel { request -> calls(delegate("p${request.messages.size}", "search", "find a hotel")) }
        val parent = createAgent<Customer> {
            model = parentModel
            executionStore = store
            maxSteps = 20
            childAgent("search", endless, "Finds hotels") { _, _ -> ToolDecision.Allow }
        }

        val stopped = assertFailsWith<LimitExceededException> { parent.start("Find a hotel", alice, "r1", owner = aliceOwner) }

        assertTrue("limit of 64 provider attempts (maxProviderAttempts, " in stopped.message!!, stopped.message)
        assertEquals(64, parentModel.requests.size + childModel.requests.size)
    }

    @Test
    fun `a budget of the root holds over its grandchild`() = runBlocking {
        // The root and the middle agent spend 11 tokens each before the grandchild's first call spends 7.
        for ((limit, grandchildCalls) in listOf(22 to 0, 29 to 1, 30 to 2)) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val middle = shop.parent(store, shop.child(store))
            val root = shop.parent(store, middle) { middleware { use(budgetMiddleware(maxTokens = limit)) } }

            assertFailsWith<BudgetExceededException>("$limit") { root.start("Reserve", alice, "r1", owner = aliceOwner) }

            assertEquals(grandchildCalls, shop.childRequests.get(), "limit $limit")
        }
    }

    @Test
    fun `a budget above a child counts an estimate where the child's provider reports no usage`() = runBlocking {
        val silent = FakeModel { request ->
            shop.childRequests.incrementAndGet()
            if (request.messages.none { it is Message.ToolOutput }) {
                calls(ToolCall("c1", "reserve", buildJsonObject { put("item", "lamp") }))
            } else {
                ModelResponse(Message.Assistant("reserved"))
            }
        }
        val budgeted = shop.parent(store, shop.child(store, model = silent)) { middleware { use(budgetMiddleware(maxTokens = 100_000)) } }

        val turn = assertIs<Turn.Completed>(budgeted.start("Reserve", alice, "r1", owner = aliceOwner))

        // The parent's own two calls report 20 input and 2 output tokens.
        assertTrue(turn.result.usage.inputTokens > 20, "${turn.result.usage}")
        assertTrue(turn.result.usage.outputTokens > 2, "${turn.result.usage}")
    }

    @Test
    fun `a child's receipt read back twice is charged once and gives no attempt back`() = runBlocking {
        var down = false
        val watched = WatchedStore(store) { runId, _, _ -> if (down && runId == "r1") throw IllegalStateException("store down") }
        val parent = { shop.parent(watched, shop.child(watched)) }
        // The root's store fails from the child's last answer on, so its receipt is written and the root never settles.
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) down = true }

        assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status)
        assertFailsWith<IllegalStateException> { parent().resume("r1", alice, aliceOwner) }
        down = false
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(30, turn.result.usage.inputTokens)
        assertEquals(6, turn.result.usage.outputTokens)
        assertEquals(4, turn.result.providerAttempts)
        assertEquals(2, shop.childRequests.get())
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation that pauses counts once against a tool call limit, however often it is resumed`() = runBlocking {
        for (cap in listOf<() -> AgentMiddleware<Customer>>({ toolCallLimitMiddleware(1) }, { toolCallLimitMiddleware("stock", 1) })) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val parent = { shop.parent(store, shop.child(store, approval = true)) { middleware { use(cap()) } } }
            val alias = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single().approvalId
            repeat(2) { assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner)) }

            assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(alias, by = "manager-bob")))

            assertEquals(listOf("lamp"), shop.reserved)
        }
    }

    @Test
    fun `a second delegation is over a limit of one, after a pause of the first`() = runBlocking {
        val twice = TurnScript(calls(delegate("p1")), calls(delegate("p2")))
        val parent = {
            shop.parent(store, shop.child(store, approval = true), model = twice.model()) { middleware { use(toolCallLimitMiddleware(1)) } }
        }
        val alias = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single().approvalId

        assertFailsWith<LimitExceededException> {
            parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(alias, by = "manager-bob"))
        }

        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation counted before a pause stays counted when a middleware answers it on the resume`() = runBlocking {
        val twice = TurnScript(calls(delegate("p1")), calls(delegate("p2")))
        var answers = false
        val parent = {
            shop.parent(store, shop.child(store, approval = true), model = twice.model()) {
                middleware {
                    wrapToolCall { request, handler -> if (answers && twice.requests.size == 1) ToolResult(request.call.id, "skipped") else handler(request) }
                    use(toolCallLimitMiddleware(1))
                }
            }
        }
        assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))
        answers = true

        assertFailsWith<LimitExceededException> { parent().resume("r1", alice, aliceOwner) }

        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a paused child is charged at the pause and not again when it is resumed`() = runBlocking {
        val parent = { shop.parent(store, shop.child(store, approval = true)) { maxProviderAttempts = 4 } }
        var turn = parent().start("Reserve", alice, "r1", owner = aliceOwner)
        val alias = assertIs<Turn.AwaitingApproval>(turn).approvals.single().approvalId
        repeat(3) { assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner)) }

        turn = parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(alias, by = "manager-bob"))

        val done = assertIs<Turn.Completed>(turn)
        assertEquals(30, done.result.usage.inputTokens)
        assertEquals(6, done.result.usage.outputTokens)
        assertEquals(4, done.result.providerAttempts)
    }

    /** The parent of [Shop] whose model delegates twice, the second time after the first task came back. */
    private fun twice(): ChatModel = FakeModel { request ->
        when (val done = request.messages.count { it is Message.ToolOutput }) {
            0, 1 -> calls(delegate("p${done + 1}"))
            else -> ModelResponse(Message.Assistant("done"))
        }
    }

    @Test
    fun `a paused delegation counts once against the tool call limit, however often it is resumed`() = runBlocking {
        val parent = { shop.parent(store, shop.child(store, approval = true)) { middleware { use(toolCallLimitMiddleware(1)) } } }
        val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))
        repeat(2) { assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner)) }

        val turn = parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))

        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation that paused two agents down counts once at each level`() = runBlocking {
        val root = {
            val middle = shop.parent(store, shop.child(store, approval = true)) { middleware { use(toolCallLimitMiddleware(1)) } }
            shop.parent(store, middle) { middleware { use(toolCallLimitMiddleware(1)) } }
        }
        val paused = assertIs<Turn.AwaitingApproval>(root().start("Reserve", alice, "r1", owner = aliceOwner))

        val turn = root().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))

        assertIs<Turn.Completed>(turn)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a paused delegation holds its place in the tool call limit, and one that format 5 counted as used counts once`() = runBlocking {
        val parent = {
            shop.parent(store, shop.child(store, approval = true), model = twice()) { middleware { use(toolCallLimitMiddleware(1)) } }
        }
        val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))
        val stored = store.loadRun("r1")!!.run
        val held = buildJsonObject { put("used", 0); put("held", buildJsonObject { put("0:0", 1) }) }
        assertEquals(buildJsonObject { put("toolCalls#1", held) }, stored.state.jsonObject["limits"])
        val counts = buildJsonObject { put("toolCalls@0", 1) }
        store.withRunLease("r1") {
            store.saveRun("r1", stored.status, asFormatFive(stored.state.jsonObject, "limitCounts" to counts), stored.version)
        }

        // The first delegation has its place, so its child ends; the second one has none.
        assertFailsWith<LimitExceededException> {
            parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }

        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation whose child returned before its parent stopped counts once`() = runBlocking {
        var down = false
        val watched = WatchedStore(store) { runId, _, _ -> if (down && runId == "r1") throw IllegalStateException("store down") }
        val parent = { shop.parent(watched, shop.child(watched)) { middleware { use(toolCallLimitMiddleware(1)) } } }
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) down = true }
        assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        down = false

        val turn = parent().resume("r1", alice, aliceOwner)

        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(turn).result.text)
    }

    @Test
    fun `the call after a resumed delegation is refused at the limit`() = runBlocking {
        val parent = {
            shop.parent(store, shop.child(store, approval = true), model = twice()) { middleware { use(toolCallLimitMiddleware(1)) } }
        }
        val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        val stopped = assertFailsWith<LimitExceededException> {
            parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }

        assertTrue("Tool call limit of 1" in stopped.message!!, stopped.message)
        assertEquals(listOf("lamp"), shop.reserved, "the first delegation had room")
        assertEquals(null, store.loadRun(childRunId("r1", 1, 0)), "the second delegation started a child")
    }

    @Test
    fun `two delegations of one reply never start, and two that pause one after the other count once each`() = runBlocking {
        val model = FakeModel { request ->
            when (val done = request.messages.count { it is Message.ToolOutput }) {
                0 -> calls(delegate("p1"), delegate("p2"))
                else -> calls(delegate("p${done + 1}"))
            }
        }
        val parent = { shop.parent(store, shop.child(store, approval = true), model = model) { middleware { use(toolCallLimitMiddleware(2)) } } }
        fun approve(turn: Turn) = ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(turn).approvals.single().approvalId, by = "manager-bob")

        val first = parent().start("Reserve", alice, "r1", owner = aliceOwner)
        val refused = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("p1", "p2"), refused.map { it.toolCallId })
        assertTrue(refused.all { it.isError && "KAIT-E135" in it.text }, refused.toString())
        assertEquals(listOf(null, null), listOf(0, 1).map { store.loadRun(childRunId("r1", 0, it)) }, "a refused delegation started a child")

        assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner))
        val second = parent().resume("r1", alice, aliceOwner, approve(first))
        assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner))
        val stopped = assertFailsWith<LimitExceededException> { parent().resume("r1", alice, aliceOwner, approve(second)) }

        assertTrue("Tool call limit of 2" in stopped.message!!, stopped.message)
        assertEquals(listOf("lamp", "lamp"), shop.reserved, "both delegations had room")
        assertEquals(null, store.loadRun(childRunId("r1", 3, 0)), "the third delegation started a child")
    }

    @Test
    fun `a delegation resumed under a lower tool call limit is refused`() = runBlocking {
        val parent = { limit: Int ->
            shop.parent(store, shop.child(store, approval = true), model = twice()) { middleware { use(toolCallLimitMiddleware(limit)) } }
        }
        val first = assertIs<Turn.AwaitingApproval>(parent(2).start("Reserve", alice, "r1", owner = aliceOwner))
        val second = assertIs<Turn.AwaitingApproval>(
            parent(2).resume("r1", alice, aliceOwner, ApprovalDecision.approve(first.approvals.single().approvalId, by = "manager-bob")),
        )

        assertFailsWith<LimitExceededException> {
            parent(1).resume("r1", alice, aliceOwner, ApprovalDecision.approve(second.approvals.single().approvalId, by = "manager-bob"))
        }

        assertEquals(listOf("lamp"), shop.reserved)
    }
}
