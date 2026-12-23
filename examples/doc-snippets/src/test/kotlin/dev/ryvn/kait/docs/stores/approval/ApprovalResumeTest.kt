@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.approval

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ApprovalResumeTest {
    @TempDir
    lateinit var directory: Path

    private val session = Session("sam", canRefund = true)

    @BeforeTest
    fun noRefundYet() = refunds.clear()

    private suspend fun database(): SQLiteDataSource {
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" }
        JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).createSchema()
        return dataSource
    }

    @Test
    fun `the page's refund waits for a manager and then runs once, however often its code runs again`() = runBlocking {
        val dataSource = database()
        val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)

        refundAfterApproval(FakeModel.scripted(), dataSource, session)
        val waiting = store.loadRun("refund-o-1")!!.approvals.single()
        val paidWhileWaiting = refunds.toList()
        store.decideApproval("refund-o-1", waiting.approvalId, approved = true, decidedBy = "manager-ann")
        repeat(2) { refundAfterApproval(FakeModel.scripted(), dataSource, session) }

        assertEquals(ApprovalState.Pending, waiting.state)
        assertEquals(emptyList(), paidWhileWaiting)
        assertEquals(listOf("refund:o-1"), refunds)
    }

    @Test
    fun `a model that calls the page's refund tool by itself refunds nothing`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("refund", buildJsonObject { put("orderId", "o-2"); put("amount", 40) }),
        )
        val agent = refundAfterApproval(model, database(), session)

        val refused = assertFailsWith<KaitConfigurationException> { agent.invoke("Refund order o-2", session) }

        assertEquals("KAIT-E135", refused.code)
        assertEquals(emptyList(), refunds)
    }
}
