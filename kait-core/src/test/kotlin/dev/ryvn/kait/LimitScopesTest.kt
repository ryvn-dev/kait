@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A limit over a turn goes on where the turn stopped; one over an invocation starts again with each resume. */
class LimitScopesTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private fun ModelResponse.costing(input: Int, output: Int): ModelResponse = withUsage(Usage(input, output))

    /** Pauses a turn of [script] for a person, then resumes it approved with a new agent; [settings] apply to both. */
    private suspend fun approved(
        script: TurnScript,
        use: List<AgentMiddleware<Customer>> = emptyList(),
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Turn {
        val waiting = desk.agent(script.model(), store, use = use, settings = settings).start("Book it", alice, "r1", owner = aliceOwner)
        val id = assertIs<Turn.AwaitingApproval>(waiting).approvals.single().approvalId
        return desk.agent(script.model(), store, use = use, settings = settings)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
    }

    @Test
    fun `a budget counts the tokens and the cost from before a pause`() = runBlocking {
        val budgets = listOf<() -> AgentMiddleware<Customer>>(
            { budgetMiddleware(maxTokens = 60) },
            { budgetMiddleware(maxCost = 60.0, pricing = TokenPricing(1_000_000.0, 1_000_000.0)) },
        )
        for (budget in budgets) {
            val store = InMemoryExecutionStore()
            val script = TurnScript(calls(book("c1")).costing(30, 10), calls(search("c2")).costing(30, 10))
            val waiting = desk.agent(script.model(), store, use = listOf(budget())).start("Book it", alice, "r1", owner = aliceOwner)
            val id = assertIs<Turn.AwaitingApproval>(waiting).approvals.single().approvalId

            val over = assertFailsWith<BudgetExceededException> {
                desk.agent(script.model(), store, use = listOf(budget()))
                    .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
            }

            assertEquals(80, over.usage.totalTokens)
            assertEquals(2, script.requests.size)
        }
    }

    @Test
    fun `a budget counts the tokens from before a crash`() = runBlocking {
        val script = TurnScript(calls(note("c1", "one")).costing(30, 10), calls(search("c2")).costing(30, 10))
        var stopped = false
        val stops = WatchedStore(store) { _, _, _ -> if (desk.ops.isNotEmpty() && !stopped) throw IOException("the process stopped") }
        assertFailsWith<IOException> {
            desk.agent(script.model(), stops, use = listOf(budgetMiddleware(maxTokens = 60))).start("Note it", alice, "r1", owner = aliceOwner)
        }
        stopped = true

        val over = assertFailsWith<BudgetExceededException> {
            desk.agent(script.model(), store, use = listOf(budgetMiddleware(maxTokens = 60))).resume("r1", alice, aliceOwner)
        }

        assertEquals(80, over.usage.totalTokens)
        assertEquals(listOf("note one"), desk.ops)
    }

    @Test
    fun `the steps of a turn count on after a pause`() = runBlocking {
        assertFailsWith<MaxStepsExceededException> { approved(TurnScript(calls(book("c1")), calls(search("c2")))) { maxSteps = 2 } }
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `the provider attempts of a turn count on after a pause`() = runBlocking {
        val script = TurnScript(calls(book("c1")))

        assertFailsWith<LimitExceededException> { approved(script) { maxProviderAttempts = 1 } }

        assertEquals(1, script.requests.size)
    }

    @Test
    fun `the answers a turn may reject count on after a pause`() = runBlocking {
        val picky = object : AgentMiddleware<Customer> {
            override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: Customer): AgentState {
                if ((state.messages.last() as Message.Assistant).toolCalls.isEmpty()) turn.reask("Say more.")
                return state
            }
        }
        val script = TurnScript(ModelResponse(Message.Assistant("no")), calls(book("c1")), ModelResponse(Message.Assistant("still no")))

        assertFailsWith<AnswerRejectedException> { approved(script, listOf(picky)) { maxReasks = 1 } }

        assertEquals(3, script.requests.size)
    }

    @Test
    fun `the run timeout starts again with a resume`() = runBlocking {
        val slow = object : AgentMiddleware<Customer> {
            override suspend fun beforeModel(state: AgentState, context: Customer): AgentState = state.also { delay(1_100.milliseconds) }
        }

        assertIs<Turn.Completed>(approved(TurnScript(calls(book("c1"))), listOf(slow)) { timeout = 2.seconds })
        Unit
    }
}
