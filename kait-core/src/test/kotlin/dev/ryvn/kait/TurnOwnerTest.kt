@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class TurnOwnerTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): String =
        assertIs<Turn.AwaitingApproval>(
            desk.agent(script.model(), store).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        ).approvals.single().approvalId

    @Test
    fun `resuming a run the store does not have is a coded conflict`() = runBlocking {
        val unknown = assertFailsWith<ExecutionConflictException> {
            desk.agent(TurnScript().model(), store).resume("r9", alice, aliceOwner)
        }

        assertEquals(ExecutionConflictReason.RunNotFound, unknown.reason)
        assertEquals("KAIT-E126", unknown.code)
        assertNull(unknown.actualVersion)
    }

    @Test
    fun `an agent with a tool that needs a person starts a turn only for an owner`() = runBlocking {
        val missing = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript(calls(book("c1"))).model(), store).start("Book it", context = alice, runId = "r1", owner = null)
        }

        assertEquals("KAIT-E222", missing.code)
        assertNull(store.loadRun("r1"))
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `another owner resuming the run gets the conflict an unknown run gets, and nothing is recorded`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)
        val versionBefore = store.loadRun("r1")!!.run.version

        val bob = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, TurnOwner("bob", "acme"), ApprovalDecision.approve(id, by = "manager-bob"))
        }
        val otherTenant = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), store).resume("r1", alice, aliceOwner.withTenant("globex"), ApprovalDecision.approve(id, by = "manager-bob"))
        }
        val nobody = assertFailsWith<ExecutionConflictException> {
            desk.agent(script.model(), InMemoryExecutionStore(clock = clock)).resume("r1", alice, aliceOwner)
        }

        assertEquals(ExecutionConflictReason.RunNotFound, bob.reason)
        assertEquals(nobody.message, bob.message)
        assertEquals(nobody.message, otherTenant.message)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", id)!!.state)
        assertEquals(versionBefore, store.loadRun("r1")!!.run.version)
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `the owner that started the turn resumes it`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)

        val done = desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        assertEquals("done", assertIs<Turn.Completed>(done).result.text)
        assertEquals(listOf("book hotel-1"), desk.ops)
    }

    @Test
    fun `an owner is a plain value`() {
        val owner = TurnOwner(principal = "alice", tenant = "acme")

        assertEquals(TurnOwner("alice", "acme"), owner)
        assertEquals(TurnOwner("ann", "acme"), owner.withPrincipal("ann"))
        assertEquals(TurnOwner("alice", "globex"), owner.withTenant("globex"))
        assertFailsWith<IllegalArgumentException> { TurnOwner(" ", "acme") }
        assertFailsWith<IllegalArgumentException> { TurnOwner("alice", "") }
    }
}
