@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TurnDataTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): String =
        assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).start("Book it for card 4242", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single().approvalId

    /** The keys of the run's state: a finished turn keeps who owned it and nothing of what was said or called. */
    private suspend fun stateKeys(): Set<String> = store.loadRun("r1")!!.run.state.jsonObject.keys

    @Test
    fun `a paused turn keeps its history and arguments in the run state, a completed one drops them`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)
        val pausedState = store.loadRun("r1")!!.run.state.toString()
        assertTrue("card 4242" in pausedState && "hotel-1" in pausedState, pausedState)

        desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertEquals(setOf("kaitTurn", "owner", "phase"), stateKeys())
    }

    @Test
    fun `a turn that fails for good after a pause drops its history and arguments too`() = runBlocking {
        val id = paused(TurnScript(calls(book("c1"))))
        val failing = FakeModel { throw IllegalStateException("model down") }

        assertFails { desk.agent(failing, store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob")) }

        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertEquals(setOf("kaitTurn", "owner", "phase"), stateKeys())
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `a turn the conversation moved past keeps its state, so the application decides what to do with it`() = runBlocking {
        val history = InMemoryCheckpointer()
        val script = TurnScript(calls(book("c1")))
        val id = assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store, checkpointer = history).start("Book it", alice, "r1", "t1", aliceOwner),
        ).approvals.single().approvalId
        desk.agent(TurnScript().model(), store, checkpointer = history).invoke("Another question", alice, "t1")

        assertFails {
            desk.agent(script.model(), store, checkpointer = history)
                .resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))
        }

        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        assertTrue("messages" in stateKeys())
    }
}
