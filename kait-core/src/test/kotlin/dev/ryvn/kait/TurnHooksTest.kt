@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun `a turn cancelled before its first save runs its hooks again on the resume and asks the model once`() = runBlocking {
        val script = TurnScript()
        val held = CompletableDeferred<Unit>()
        val holding = object : AgentMiddleware<Customer> {
            override suspend fun beforeModel(state: AgentState, context: Customer): AgentState {
                seen += "beforeModel"
                if (held.complete(Unit)) awaitCancellation()
                return state
            }
        }
        val agent = { desk.agent(script.model(), store, use = listOf(hooks, holding)) }
        val cut = launch { agent().start("Hello", context = alice, runId = "r1", owner = aliceOwner) }
        held.await()
        cut.cancelAndJoin()

        assertEquals(listOf("before", "beforeModel", "after Cancelled while Running"), seen)
        assertEquals(0, script.requests.size)
        seen.clear()

        assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner))

        assertEquals(listOf("before", "beforeModel", "after Completed 'done' while Running"), seen)
        assertEquals(1, script.requests.size)
    }

    @Test
    fun `a turn that stops and can be resumed tells afterAgent, and its resume tells afterAgent its own end`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        var answers = false
        val model = FakeModel {
            if (answers) {
                ModelResponse(Message.Assistant("done"))
            } else if (asked.complete(Unit)) {
                awaitCancellation()
            } else {
                throw ProviderException(401, "invalid api key")
            }
        }
        val agent = { desk.agent(model, store, use = listOf(hooks)) }
        val cut = launch { agent().start("Hello", context = alice, runId = "r1", owner = aliceOwner) }
        asked.await()
        cut.cancelAndJoin()
        assertFailsWith<ProviderException> { agent().resume("r1", alice, aliceOwner) }
        answers = true
        assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner))

        val ends = listOf("after Cancelled while Running", "after Failed while Running", "after Completed 'done' while Running")
        assertEquals(listOf("before") + ends, seen)
    }
}
