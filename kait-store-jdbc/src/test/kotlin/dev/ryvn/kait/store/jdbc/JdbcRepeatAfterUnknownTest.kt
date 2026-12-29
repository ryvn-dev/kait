@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** A write whose outcome is unknown in one database, and other processes whose models ask for the same write. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRepeatAfterUnknownTest {

    /** A new store over the tables of this test, as a separate process would open it. */
    protected abstract fun store(): JdbcExecutionStore

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @Serializable
    private data class Refund(val order: String)

    private val sent = CopyOnWriteArrayList<String>()
    private val step = StepKey("tool-call:0:0", 0)

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        store().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    /** A new agent, as another process would build it, whose first refund of all loses its answer. */
    private fun agent(store: ExecutionStore, times: Int): Agent<Unit> = createAgent<Unit> {
        val refund = FakeStep.toolCall("refund", buildJsonObject { put("order", "o-7") })
        model = FakeModel.ofSteps(*Array(times) { refund }, FakeStep.reply("done"))
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Refund>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> key(it.order) }) { _, _, key ->
                sent += key
                if (sent.size == 1) throw IOException("The answer was lost.")
                "refunded"
            }
        }
    }

    private var key: (String) -> String = { "refund:$it" }

    private suspend fun outcomes(runId: String): List<ToolCallOutcome> =
        assertIs<Turn.Completed>(agent(store(), times = 1).start("Refund o-7", Unit, runId, owner = null)).result.toolCalls.map { it.outcome }

    @Test
    fun `neither the turn nor another process sends a write that is open, until it is settled`() = runBlocking {
        for (name in listOf("short", "long".padEnd(600, '-'))) {
            sent.clear()
            key = { "refund:$it:$name" }
            val first = "first ${name.take(5)}"
            assertFailsWith<ExecutionConflictException> { agent(store(), times = 2).start("Refund o-7", Unit, first, owner = null) }
            assertEquals(listOf(ToolCallOutcome.Rejected), outcomes("second ${name.take(5)}"))
            assertEquals(1, sent.size)
            assertEquals(listOf(first to step), store().openWrites().map { it.runId to it.step })

            store().reconcileCompleted(first, step, "refunded, receipt 9")

            assertEquals(listOf(ToolCallOutcome.Completed), outcomes("third ${name.take(5)}"), "a key that is settled is Kait's to pass on, not to answer")
            assertEquals(List(2) { key("o-7") }, sent)
        }
    }
}
