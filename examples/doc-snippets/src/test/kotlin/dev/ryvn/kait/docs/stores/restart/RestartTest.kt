@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.restart

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours

@Serializable
data class Refund(val order: String)

class Staff(val user: String)

class RestartTest {
    @TempDir
    lateinit var directory: Path

    private val refunds = mutableListOf<String>()

    /** A store object of its own over the one database file, as each process has. */
    private fun openStore() = JdbcExecutionStore(
        SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" },
        JdbcDialect.Sqlite,
    )

    private fun refundAgent(store: ExecutionStore) = createAgent<Staff>(
        FakeModel.byRound(FakeStep.toolCall("refund", """{"order":"order-1"}"""), FakeStep.reply("Refunded.")),
    ) {
        executionStore = store
        tools {
            writeTool<Refund>(
                "refund",
                "Refunds an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                approval = requireApproval(
                    principal = { _, staff -> staff.user },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, decidedBy -> decidedBy == "manager-ann" },
                    expiresIn = 1.hours,
                ),
            ) { _, _, key -> refunds += key; "refunded" }
        }
    }

    @Test
    fun `a run that waits in one process is finished by the next one`() = runBlocking {
        val owner = TurnOwner(principal = "sam", tenant = "acme")

        val store = openStore()
        store.createSchema()
        val first = refundAgent(store).start("Refund order-1.", Staff("sam"), runId = "case-42", owner = owner)
        assertIs<Turn.AwaitingApproval>(first)
        assertEquals(emptyList(), refunds)

        // The restart: a new store, a new agent and a new model. Only the file is the same.
        val restarted = refundAgent(openStore())
        val waiting = restarted.pendingApprovals("case-42", owner).single()
        val yes = ApprovalDecision.approve(waiting.approvalId, by = "manager-ann")
        val second = restarted.resume("case-42", Staff("sam"), owner, yes)

        assertEquals("Refunded.", assertIs<Turn.Completed>(second).result.text)
        assertEquals(listOf("refund:order-1"), refunds)
    }
}
