package dev.ryvn.kait.docs.guide.verify

import java.sql.Connection
import javax.sql.DataSource

// region desk
/** What the desk needs of its payment provider; in production this is a client of it. */
fun interface Payments {
    fun refund(order: String, cents: Int, key: String): String
}

class RefundDesk(private val database: DataSource, private val payments: Payments) {
    fun refund(order: String, cents: Int): String = database.connection.use { connection ->
        connection.receiptOf(order) ?: payments.refund(order, cents, key = "refund-$order").also { connection.note(order, it) }
    }
}
// endregion

private fun Connection.note(order: String, receipt: String) {
    prepareStatement("INSERT INTO refunds VALUES (?, ?)").use {
        it.setString(1, order)
        it.setString(2, receipt)
        it.executeUpdate()
    }
}

private fun Connection.receiptOf(order: String): String? = prepareStatement("SELECT receipt FROM refunds WHERE order_id = ?").use {
    it.setString(1, order)
    it.executeQuery().use { row -> if (row.next()) row.getString(1) else null }
}
