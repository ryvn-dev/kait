@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.event.Level
import org.sqlite.SQLiteDataSource
import kotlin.test.assertEquals

@Serializable
private data class LeasedRefund(val order: String)

/** An agent that can write gets the warning about missing run leases for a wrapped [JdbcExecutionStore], not for the store. */
class JdbcStoreLeaseWarningTest {
    private class Notifying(inner: ExecutionStore) : ExecutionStore by inner

    @BeforeEach
    fun clear() = CapturedLogs.clear()

    /** The stores of the warnings that building an agent with a write tool on [store] logs. */
    private fun warnedFor(store: ExecutionStore): List<Any?> {
        CapturedLogs.clear()
        createAgent {
            model = FakeModel.scripted("done")
            executionStore = store
            tools {
                writeTool<LeasedRefund>(
                    "refund", "Refunds an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { refund, _ -> refund.order },
                ) { _, _, _ -> "refunded" }
            }
        }
        return CapturedLogs.from("dev.ryvn.kait").filter { it.level == Level.WARN }.map { it.keyValues["store"] }
    }

    @Test
    fun `the JDBC store has leases, and a wrapper that forwards only the store loses them`() {
        val store = JdbcExecutionStore(SQLiteDataSource(), JdbcDialect.Sqlite)

        assertEquals(emptyList(), warnedFor(store))
        assertEquals(listOf<Any?>("Notifying"), warnedFor(Notifying(store)))
    }
}
