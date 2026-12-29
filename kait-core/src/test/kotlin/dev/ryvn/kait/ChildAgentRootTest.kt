@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** What the root of a delegation answers for: its child's approvals, shown and decided there alone, and the leases of both runs. */
class ChildAgentRootTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val grandchild: String = childRunId(child, 0, 0)
    private val shop = Shop()
    private val store = InMemoryExecutionStore()

    private fun parent(over: ExecutionStore = store) = shop.parent(over, shop.child(over, approval = true))

    /** A parent over a middle agent over the agent that reserves with an approval. */
    private fun root(over: ExecutionStore = store) = shop.parent(over, parent(over))

    private suspend fun paused(agent: Agent<Customer>): PendingApproval =
        assertIs<Turn.AwaitingApproval>(agent.start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single()

    /** What run [runId]'s record says of its approvals, in order. */
    private suspend fun approvalEvents(runId: String): List<String> =
        store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }
            .filter { it.startsWith("approval.") }

    private suspend fun conflict(block: suspend () -> Unit): ExecutionConflictReason =
        assertFailsWith<ExecutionConflictException> { block() }.reason

    @Test
    fun `a decision on a child's approval from another tenant or under an unknown id records nothing, and a repeated one is recorded once`() =
        runBlocking {
            val alias = paused(parent()).approvalId
            val approve = ApprovalDecision.approve(alias, by = "manager-bob")
            val approvalId = store.loadRun(child)!!.approvals.single().approvalId
            val globex = aliceOwner.withTenant("globex")

            assertEquals(ExecutionConflictReason.RunNotFound, conflict { parent().decide("r1", globex, approve) })
            assertEquals(ExecutionConflictReason.RunNotFound, conflict { parent().resume("r1", alice, globex, approve) })
            assertEquals(ExecutionConflictReason.RunNotFound, conflict { parent().pendingApprovals("r1", globex) })
            // The child's own approval id is no name a caller can decide it by, any more than one nobody issued.
            for (unknown in listOf("no-such-alias", approvalId)) {
                val decision = ApprovalDecision.approve(unknown, by = "manager-bob")
                assertEquals("KAIT-E139", assertFailsWith<KaitConfigurationException> { parent().decide("r1", aliceOwner, decision) }.code)
                assertEquals("KAIT-E139", assertFailsWith<KaitConfigurationException> { parent().resume("r1", alice, aliceOwner, decision) }.code)
            }
            assertEquals(ApprovalState.Pending, store.loadApproval(child, approvalId)!!.state)
            assertEquals(listOf("approval.requested"), approvalEvents(child))

            repeat(2) { assertEquals(emptyList(), parent().decide("r1", aliceOwner, approve)) }
            val reject = ApprovalDecision.reject(alias, by = "manager-bob", message = "No.")
            assertEquals(ExecutionConflictReason.ApprovalDecided, conflict { parent().decide("r1", aliceOwner, reject) })

            assertEquals(listOf("approval.requested", "approval.approved"), approvalEvents(child))
            assertEquals(emptyList(), approvalEvents("r1"))
            assertEquals(emptyList(), shop.reserved)
            assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
            assertEquals(listOf("lamp"), shop.reserved)
            assertEquals(listOf("approval.requested", "approval.approved", "approval.used"), approvalEvents(child))
        }

    @Test
    fun `the root shows the arguments and the binding of the write that waits, one and two agents down`() = runBlocking {
        for ((runId, agent) in listOf(child to ::parent, grandchild to ::root)) {
            val store = InMemoryExecutionStore()
            val lamp = buildJsonObject { put("item", "lamp") }

            val pending = paused(agent(store))

            val waiting = store.loadRun(runId)!!.approvals.single()
            val read = agent(store).pendingApprovals("r1", aliceOwner).single()
            val asApprover = agent(store).pendingApprovalsFor("r1", pending.approvalId, "manager-bob").single()
            for (shown in listOf(pending, read, asApprover)) {
                assertEquals(lamp, shown.arguments, runId)
                assertEquals(waiting.binding, shown.binding, runId)
                assertEquals(canonicalArgumentsHash(lamp), shown.binding.argumentsHash, runId)
                assertEquals("reserve" to "c1", shown.toolName to shown.toolCallId, runId)
                assertEquals(pending.approvalId, shown.approvalId, runId)
                assertNotEquals(waiting.approvalId, shown.approvalId, runId)
            }
        }
    }

    @Test
    fun `a resume without decisions records no verdict, whether it pauses again or goes on with a stopped child`() = runBlocking {
        var rotated = false
        shop.onChildModel = { if (!rotated && shop.reserved.isNotEmpty()) throw ProviderException(401, "credentials refused") }
        val alias = paused(parent()).approvalId

        val again = assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner))

        assertEquals(alias, again.approvals.single().approvalId)
        val waiting = store.loadRun(child)!!.approvals.single()
        assertEquals(ApprovalState.Pending, waiting.state)
        assertNull(waiting.decidedBy)
        assertEquals(listOf("approval.requested"), approvalEvents(child))

        val approve = ApprovalDecision.approve(alias, by = "manager-bob")
        assertFailsWith<ProviderException> { parent().resume("r1", alice, aliceOwner, approve) }
        val decided = approvalEvents(child)
        assertEquals(listOf("approval.requested", "approval.approved", "approval.used"), decided)
        assertEquals(emptyList(), parent().pendingApprovals("r1", aliceOwner))
        rotated = true
        assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals(decided, approvalEvents(child))
        assertEquals(emptyList(), approvalEvents("r1"))
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `the leases of a delegation are taken from the root down and given up from the child up, also when it pauses`() = runBlocking {
        val notes = CopyOnWriteArrayList<String>()
        val names = mapOf("r1" to "root", child to "child", grandchild to "grandchild")
        val leases = WatchedLeases(
            store, taken = { runId -> notes += "take ${names[runId]}" }, givenUp = { runId -> notes += "give up ${names[runId]}" },
        )
        val order = listOf("take root", "take child", "take grandchild", "give up grandchild", "give up child", "give up root")

        val alias = paused(root(leases)).approvalId

        assertEquals(order, notes)
        for (runId in listOf("r1", child, grandchild)) assertNull(store.leaseState(runId)!!.second, names[runId])
        store.withRunLease("r1") { store.withRunLease(child) { store.withRunLease(grandchild) { } } }
        notes.clear()
        val approve = ApprovalDecision.approve(alias, by = "manager-bob")
        assertIs<Turn.Completed>(root(leases).resume("r1", alice, aliceOwner, approve))
        assertEquals(order, notes)
        assertEquals(listOf("lamp"), shop.reserved)
    }
}
