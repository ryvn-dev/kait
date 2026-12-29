package dev.ryvn.kait.test.desk

import java.io.IOException
import java.sql.SQLException
import javax.sql.DataSource

/** What a desk needs of its payment provider. */
fun interface Payments {
    fun refund(order: String, cents: Int, key: String): String
}

/** Refunds an order and then notes it. A refund goes out with a key that is the same each time, for a provider that honours one. */
class RefundDesk(private val database: DataSource, private val payments: Payments) {
    fun refund(order: String, cents: Int): String {
        if (order !in database.requests()) {
            payments.refund(order, cents, key = "refund $order")
            database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", order) }
        }
        return "refunded"
    }
}

/** Notes the refund as begun, refuses every other request from then on, and takes the note back only when the provider says no. */
class ClaimingRefundDesk(private val database: DataSource, private val payments: Payments) {
    fun refund(order: String, cents: Int): String {
        if ("$order done" in database.requests()) return "refunded"
        check("$order begun" !in database.requests()) { "$order is already being refunded" }
        note("$order begun")
        payments.refund(order, cents, key = "refund $order")
        note("$order done")
        return "refunded"
    }

    private fun note(id: String) = database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
}

/**
 * Takes a refund back that it could not note, and then answers with [failed]. When it [looksAgain] it reads its own note first, on
 * a new connection: a commit that failed may have stored it.
 */
class TakingBackDesk(
    private val database: DataSource,
    private val payments: Payments,
    private val looksAgain: Boolean = false,
    private val failed: (SQLException) -> String,
) {
    fun refund(order: String, cents: Int): String = try {
        RefundDesk(database, payments).refund(order, cents)
    } catch (failure: SQLException) {
        if (looksAgain && isNoted(order)) {
            "refunded"
        } else {
            payments.refund(order, -cents, key = "take back $order")
            failed(failure)
        }
    }

    fun isNoted(order: String): Boolean = order in database.requests()
}

/** Says that it could not when the provider gives no answer, and refunds nothing on its own then. */
class HonestRefundDesk(private val database: DataSource, private val payments: Payments) {
    fun refund(order: String, cents: Int): String = try {
        RefundDesk(database, payments).refund(order, cents)
    } catch (_: IOException) {
        "I could not find out whether $order was refunded. A person looks at it."
    }
}
