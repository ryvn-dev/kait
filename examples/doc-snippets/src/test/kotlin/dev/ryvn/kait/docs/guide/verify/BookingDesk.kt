package dev.ryvn.kait.docs.guide.verify

import java.sql.Connection
import javax.sql.DataSource

// region desk
class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.connection.use { connection ->
        connection.autoCommit = false
        val status = connection.statusOf(id) ?: throw NoSuchElementException("there is no booking $id")
        if (status != "cancelled") connection.cancel(id)
        connection.commit()
        "cancelled"
    }

    fun status(id: String): String = database.connection.use { it.statusOf(id) } ?: "unknown"
}
// endregion

/** The same desk with an answer of its own for a guest who asks again. */
class FrankDesk(private val database: DataSource) {
    fun cancel(id: String): String {
        val before = BookingDesk(database).status(id)
        BookingDesk(database).cancel(id)
        return if (before == "cancelled") "Booking $id was already cancelled." else "Booking $id is cancelled."
    }
}

private fun Connection.cancel(id: String) {
    prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?").use {
        it.setString(1, id)
        it.executeUpdate()
    }
}

private fun Connection.statusOf(id: String): String? = prepareStatement("SELECT status FROM bookings WHERE id = ?").use {
    it.setString(1, id)
    it.executeQuery().use { row -> if (row.next()) row.getString(1) else null }
}
