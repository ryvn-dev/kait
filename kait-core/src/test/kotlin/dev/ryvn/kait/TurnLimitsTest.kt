@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TurnLimitsTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript, use: List<AgentMiddleware<Customer>>): String =
        assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, use = use).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single().approvalId

    @Test
    fun `a model call limit counts the calls made before the pause`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script, listOf(modelCallLimitMiddleware(1)))

        assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = listOf(modelCallLimitMiddleware(1)))
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }
        Unit
    }

    @Test
    fun `a tool call limit counts the reads that ran before the pause`() = runBlocking {
        val script = TurnScript(calls(search("c1"), book("c2")))
        val id = paused(script, listOf(toolCallLimitMiddleware(1)))

        assertFailsWith<LimitExceededException> {
            desk.agent(script.model(), store, use = listOf(toolCallLimitMiddleware(1)))
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }
        assertEquals(listOf("search"), desk.ops)
    }

    @Test
    fun `provider attempts and usage add up over the pause`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script, emptyList())

        val done = desk.agent(script.model(), store)
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        val result = assertIs<Turn.Completed>(done).result
        assertEquals(2, result.providerAttempts)
        assertEquals(2, script.requests.size)
    }
}
