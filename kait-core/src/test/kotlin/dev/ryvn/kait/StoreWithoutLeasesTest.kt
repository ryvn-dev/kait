@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLog
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class LeaselessRefund(val order: String)

/** An agent that can write, built on a store that lost its run leases, says so once in the log. */
class StoreWithoutLeasesTest {
    private class Notifying(inner: ExecutionStore) : ExecutionStore by inner

    private class Forwarding(private val inner: RunLeases) : RunLeases by inner

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun build(store: ExecutionStore?, writes: Boolean = true): SimpleAgent = createAgent {
        model = FakeModel.scripted("one", "two")
        executionStore = store
        tools {
            readTool<LeaselessRefund>("find", "Finds an order") { _, _ -> "found" }
            if (writes) {
                writeTool<LeaselessRefund>(
                    "refund", "Refunds an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { refund, _ -> refund.order },
                ) { _, _, _ -> "refunded" }
            }
        }
    }

    private fun warnings(): List<CapturedLog> = CapturedLogs.from("dev.ryvn.kait").filter { it.level == Level.WARN }

    @Test
    fun `an agent with a write tool on a wrapped store warns once, and names what is lost and what to forward`() = runBlocking {
        val agent = build(Notifying(InMemoryExecutionStore()))
        agent.manifest()
        agent.invoke("hello")
        agent.start("hello", runId = "r1", owner = null)

        val line = warnings().single()
        assertEquals("dev.ryvn.kait.core.AgentBuild", line.logger)
        assertEquals("Notifying", line.keyValues["store"])
        assertEquals("refund", line.keyValues["writeTools"])
        for (said in listOf("run leases", "both can make the same write", "recoverTurns", "ExecutionStore by inner", "RunLeases", "withRunLease", "checkRunLease")) {
            assertTrue(said in line.message, "'$said' is missing: ${line.message}")
        }
    }

    @Test
    fun `each agent built on such a store warns for itself`() {
        val store = Notifying(InMemoryExecutionStore())
        repeat(2) { build(store) }

        assertEquals(2, warnings().size)
    }

    @Test
    fun `a store with leases, a wrapped one that forwards them, an agent that only reads and one without a store do not warn`() {
        build(InMemoryExecutionStore())
        build(Forwarding(InMemoryExecutionStore()))
        build(Notifying(InMemoryExecutionStore()), writes = false)
        build(null)

        assertEquals(emptyList(), warnings())
    }
}
