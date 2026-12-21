@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TurnHooksTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val seen = CopyOnWriteArrayList<String>()

    /** Records each beforeAgent and afterAgent, with how the run ended and the run's status while afterAgent runs. */
    private val hooks = object : AgentMiddleware<Customer> {
        override suspend fun beforeAgent(state: AgentState, context: Customer): AgentState {
            seen += "before"
            return state
        }

        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Customer): AgentState {
            val status = store.loadRun("r1")?.run?.status
            seen += when (end) {
                is RunEnd.Completed -> "after Completed '${end.result.text}' while $status"
                is RunEnd.Failed -> "after Failed while $status"
                RunEnd.Cancelled -> "after Cancelled while $status"
            }
            return state
        }
    }

    @Test
    fun `a pause reaches no afterAgent, and the turn's hooks run once around the whole turn`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val paused = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, use = listOf(hooks)).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        )

        assertEquals(listOf("before"), seen)

        val done = desk.agent(script.model(), store, use = listOf(hooks))
            .resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))

        assertEquals("done", assertIs<Turn.Completed>(done).result.text)
        assertEquals(listOf("before", "after Completed 'done' while Running"), seen)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a streamed pause ends with the awaiting turn and sends no completion`() = runBlocking {
        val script = TurnScript(calls(book("c1")))

        val items = desk.agent(script.model(), store, use = listOf(hooks))
            .streamTurn("Book it", context = alice, runId = "r1", owner = aliceOwner).toList()

        assertIs<Turn.AwaitingApproval>(items.last())
        assertTrue(items.dropLast(1).none { it is TurnEvent.Progress && it.event is AgentEvent.Completed })
        assertEquals(listOf("before"), seen)
    }
}
