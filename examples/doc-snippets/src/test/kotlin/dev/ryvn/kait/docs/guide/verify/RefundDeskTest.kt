@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours

// region test
class RefundDeskTest {
    @Test
    fun `no order is refunded twice`() = runTest {
        verifyEffects(app = { refundDesk() }, keyLifetime = 24.hours) { // how long the provider drops a repeated key
            call("refund") { it.refund("o1", cents = 5000) }
        }
    }

    private fun HostProcess.refundDesk(): RefundDesk {
        val payments = Payments { order, cents, key -> system.actBlocking(key) { "receipt for $cents cents of $order" } }
        return RefundDesk(stopping(kept { newDatabase() }), payments)
    }

    private fun newDatabase(): DataSource {
        val file = File.createTempFile("refunds", ".db").apply { deleteOnExit() }
        val database = SQLiteDataSource().apply { url = "jdbc:sqlite:$file" }
        database.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE refunds (order_id TEXT PRIMARY KEY, receipt TEXT NOT NULL)") }
        }
        return database
    }
}
// endregion

/** A client of the provider, as an application makes it. This one sends nothing. */
class PaymentClient(private val address: String) {
    fun refund(order: String, cents: Int, key: String): String = "$address: receipt for $cents cents of $order under $key"
}

/** The desk with a client in place of the double: only a wrapped one is a point to stop at. */
class RefundDeskWithAClientTest {
    @Test
    fun `a client is searched when it is wrapped and unseen when it is not`() = runTest {
        val wrapped = assertFailsWith<AssertionError> {
            verifyEffects(app = {
                // region real-client
                val client = PaymentClient("https://sandbox.payments.example")
                val payments = Payments { order, cents, key -> system.actBlocking(key) { client.refund(order, cents, key) } }
                // endregion
                RefundDesk(stopping(kept { newDatabase() }), payments)
            }) { call("refund") { it.refund("o1", cents = 5000) } }
        }.message.orEmpty()
        assertContains(wrapped, "The history, stop-after@act#1:")
        verifyEffects(app = { RefundDesk(stopping(kept { newDatabase() }), PaymentClient("https://sandbox.payments.example")::refund) }) {
            call("refund") { it.refund("o1", cents = 5000) }
        }
    }

    private fun newDatabase(): DataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("refunds", ".db").apply { deleteOnExit() }}"
        connection.use { it.createStatement().use { row -> row.executeUpdate("CREATE TABLE refunds (order_id TEXT, receipt TEXT)") } }
    }
}

/** The history of the guide: the same desk with a provider that drops no repeated key. */
class RefundDeskReportTest {
    @Test
    fun `a stop between the refund and its row pays twice`() = runTest {
        val report = assertFailsWith<AssertionError> {
            verifyEffects(app = { RefundDesk(stopping(kept { newDatabase() }), Payments { _, _, key -> system.actBlocking(key) { "receipt" } }) }) {
                call("refund") { it.refund("o1", cents = 5000) }
            }
        }.message.orEmpty()
        assertContains(report, "The process stops right after that call, before it does anything with the answer [stop-after@act#1].")
        assertContains(report, "The write with key \"refund-o1\" takes effect, for the second time.")
    }

    private fun newDatabase(): DataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("refunds", ".db").apply { deleteOnExit() }}"
        connection.use { it.createStatement().use { row -> row.executeUpdate("CREATE TABLE refunds (order_id TEXT, receipt TEXT)") } }
    }
}
