@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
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
        val parent = shop.parent(store, shop.child(store)) { maxProviderAttempts = 2 }

        val stopped = assertFailsWith<LimitExceededException> { parent.start("Reserve", alice, "r1", owner = aliceOwner) }

        assertTrue("limit of 2" in stopped.message!!, stopped.message)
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

        assertTrue("limit of 64" in stopped.message!!, stopped.message)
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
}
