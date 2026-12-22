@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.finishExpiredTurns
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** A child's approval as its root shows it: by reference, in the run's record, and once nobody decided it in time. */
class ChildAgentApprovalTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val shop = Shop()

    private fun parent(on: ExecutionStore = store) = shop.parent(on, shop.child(on, approval = true))

    private suspend fun paused(agent: Agent<Customer> = parent(), runId: String = "r1"): PendingApproval =
        assertIs<Turn.AwaitingApproval>(agent.start("Reserve", alice, runId, owner = aliceOwner)).approvals.single()

    @Test
    fun `the reference of a child's approval names the root and the alias, and decides it there`() = runBlocking {
        val pending = paused()

        val found = assertNotNull(parent().approvalByReference(assertNotNull(pending.reference)))

        assertEquals("r1", found.binding.runId)
        assertEquals(pending.approvalId, found.approvalId)
        assertFalse("kait:child:" in found.toString(), found.toString())
        assertEquals(pending.reference, parent().pendingApprovals("r1", aliceOwner).single().reference)
        parent().decide("r1", aliceOwner, ApprovalDecision.approve(found.approvalId, by = "manager-bob"))
        assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals(listOf("lamp"), shop.reserved)
        assertNull(parent().approvalByReference(pending.reference!!), "the turn went on past the child")
    }

    @Test
    fun `the reference of a grandchild's approval names the root too`() = runBlocking {
        val root = { shop.parent(store, parent()) }
        val pending = paused(root())

        val found = assertNotNull(root().approvalByReference(pending.reference!!))

        assertEquals("r1" to pending.approvalId, found.binding.runId to found.approvalId)
        root().decide("r1", aliceOwner, ApprovalDecision.approve(found.approvalId, by = "manager-bob"))
        assertIs<Turn.Completed>(root().resume("r1", alice, aliceOwner))
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation that paused twice is one call in the record, ended once`() = runBlocking {
        val pending = paused()
        assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner))
        fun kinds(record: JsonObject): List<String> =
            record["events"]!!.jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }
        val open = store.runRecord("r1")
        assertEquals(1, kinds(open).count { it == "tool.proposed" }, open.toString())
        assertEquals("paused", open["summary"]!!.jsonObject["status"]?.jsonPrimitive?.content ?: "paused")

        parent().resume("r1", alice, aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))

        val events = store.runRecord("r1")["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, events.count { it["kind"] == JsonPrimitive("tool.proposed") }, events.toString())
        assertEquals(1, events.count { it["kind"] == JsonPrimitive("tool.moved") && it["to"] == JsonPrimitive("Confirmed") }, events.toString())
        assertEquals(1, events.count { it["kind"] == JsonPrimitive("child.linked") })
        assertEquals(1, events.count { it["kind"] == JsonPrimitive("child.returned") })
        assertTrue(events.none { it["kind"]!!.jsonPrimitive.content.startsWith("step.") }, "a delegation is no write of its parent")
    }

    @Test
    fun `a turn that waits on a child's expired approval is finished with every run below it`() = runBlocking {
        val root = { shop.parent(store, parent()) }
        paused(root())
        val grandchild = childRunId(child, 0, 0)
        clock.set(at("10:33"))
        assertEquals(emptyList(), store.finishExpiredTurns(grace = 5.minutes))

        clock.set(at("10:36"))
        assertEquals(listOf("r1"), store.finishExpiredTurns(grace = 5.minutes))

        assertEquals(emptyList(), store.finishExpiredTurns(grace = 5.minutes))
        for (runId in listOf("r1", child, grandchild)) {
            val run = store.loadRun(runId)!!.run
            assertEquals(RunStatus.Finished, run.status, runId)
            assertFalse("messages" in run.state.jsonObject || "lamp" in run.state.toString(), run.state.toString())
        }
        val finished = assertFailsWith<ExecutionConflictException> { root().resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertEquals(emptyList(), store.listApprovals(limit = 10))
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a waiting child whose root is already finished is finished by the next sweep`() = runBlocking {
        paused()
        val root = store.loadRun("r1")!!.run
        // The sweep stopped between the two saves: the root is finished and its child still waits.
        store.withRunLease("r1") { store.saveRun("r1", RunStatus.Finished, root.state, root.version) }
        clock.set(at("10:20"))
        store.finishExpiredTurns(grace = 5.minutes)
        assertEquals(RunStatus.Waiting, store.loadRun(child)!!.run.status, "its approval has not expired")

        clock.set(at("10:36"))
        assertEquals(emptyList(), store.finishExpiredTurns(grace = 5.minutes), "the child is no turn of its own")

        assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status)
    }

    @Test
    fun `a turn whose child is running is left to its worker`() = runBlocking {
        paused()
        val run = store.loadRun(child)!!.run
        store.withRunLease(child) { store.saveRun(child, RunStatus.Running, run.state, run.version) }
        clock.set(at("12:00"))

        assertEquals(emptyList(), store.finishExpiredTurns(grace = 5.minutes))

        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
    }
}
