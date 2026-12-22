@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A streamed turn shows its child runs' progress under their own run ids, and ends with the root's turn alone. */
class ChildAgentStreamTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)

    private fun List<TurnEvent>.events(): List<AgentEvent> = filterIsInstance<TurnEvent.Progress>().map { it.event }

    @Test
    fun `a child's events come under its own run id and numbers, with no completion of its own`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()

        val items = shop.parent(store, shop.child(store)).streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()

        val events = items.events()
        assertEquals(setOf("r1", child), events.map { it.runId }.toSet())
        for ((runId, own) in events.groupBy { it.runId }) {
            assertEquals(own.indices.map { it.toLong() }, own.map { it.sequence }, runId)
        }
        val tools = events.filter { it is AgentEvent.ToolStarted || it is AgentEvent.ToolFinished }.map { event ->
            when (event) {
                is AgentEvent.ToolStarted -> event.runId to "start ${event.name}"
                is AgentEvent.ToolFinished -> event.runId to "finish ${event.name}"
                else -> error("not a tool event")
            }
        }
        assertEquals(listOf("r1" to "start stock", child to "start reserve", child to "finish reserve", "r1" to "finish stock"), tools)
        assertEquals("reserved the lamp", events.filter { it.runId == child }.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text })
        assertTrue(events.none { it is AgentEvent.Completed })
        assertEquals("r1", assertIs<Turn.Completed>(items.last()).runId)
        assertEquals(1, items.count { it is Turn })
    }

    @Test
    fun `a grandchild's events come under its own run id too`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val root = shop.parent(store, shop.parent(store, shop.child(store)))

        val items = root.streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()

        assertEquals(setOf("r1", child, childRunId(child, 0, 0)), items.events().map { it.runId }.toSet())
        assertEquals(1, items.count { it is Turn })
    }

    @Test
    fun `a collector that leaves at the child's write start sees nothing written, and a resume writes once`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = { shop.parent(store, shop.child(store)) }

        parent().streamTurn("Reserve", alice, "r1", owner = aliceOwner)
            .takeWhile { !(it is TurnEvent.Progress && it.event.let { event -> event is AgentEvent.ToolStarted && event.name == "reserve" }) }
            .toList()

        assertEquals(emptyList(), shop.reserved, "the write ran before its start was taken")
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
        val items = parent().streamResume("r1", alice, aliceOwner).toList()
        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(items.last()).result.text)
        assertEquals(1, items.count { it is Turn })
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a paused child shows its start once and its end when it returned`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = { shop.parent(store, shop.child(store, approval = true)) }

        val first = parent().streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()
        val alias = assertIs<Turn.AwaitingApproval>(first.last()).approvals.single().approvalId
        assertEquals(0, first.events().count { it is AgentEvent.ToolFinished }, first.toString())

        val second = parent().streamResume("r1", alice, aliceOwner, ApprovalDecision.approve(alias, by = "manager-bob")).toList()
        val finished = second.events().filterIsInstance<AgentEvent.ToolFinished>().map { it.runId to it.name }
        assertEquals(listOf(child to "reserve", "r1" to "stock"), finished)
    }
}
