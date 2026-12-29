package dev.ryvn.kait.test.desk

import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Cancels bookings. Plain JDBC: nothing in here knows that it is tested. */
class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.transaction { connection ->
        val status = connection.statusOf(id) ?: throw NoSuchElementException("there is no booking $id")
        if (status != "cancelled") connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id)
        "cancelled"
    }

    fun status(id: String): String = database.connection.use { it.statusOf(id) } ?: "unknown"
}

/** Tells a guest who asks again that it was done before, which is true and is not what the first answer said. */
class FrankDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.transaction { connection ->
        val status = connection.statusOf(id) ?: throw NoSuchElementException("there is no booking $id")
        if (status == "cancelled") return@transaction "Booking $id was already cancelled."
        connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id)
        "Booking $id is cancelled."
    }
}

/** Deletes the booking and then answers, so a guest who asks again is told that there is none. */
class DeletingDesk(private val database: DataSource) {
    fun cancel(id: String): String {
        val deleted = database.connection.use { it.run("DELETE FROM bookings WHERE id = ?", id) }
        if (deleted == 0) throw NoSuchElementException("there is no booking $id")
        return "cancelled"
    }
}

/** Commits "cancelling" before the work, against a second click, and takes it back only when the work throws. */
class ClaimingDesk(private val database: DataSource) {
    fun cancel(id: String): String {
        val status = database.connection.use { it.statusOf(id) }
        if (status == "cancelled") return "cancelled"
        check(status == "booked") { "booking $id is already being cancelled" }
        set(id, "cancelling")
        try {
            set(id, "cancelled")
        } catch (failure: Exception) {
            set(id, "booked")
            throw failure
        }
        return "cancelled"
    }

    private fun set(id: String, status: String) = database.connection.use { it.run("UPDATE bookings SET status = '$status' WHERE id = ?", id) }
}

/** Tells the guest that it did not work whenever the database throws, also when the commit went through. */
class BlamingDesk(private val database: DataSource) {
    fun cancel(id: String): String = try {
        BookingDesk(database).cancel(id)
    } catch (_: SQLException) {
        "That did not work. $id is not cancelled."
    }
}

/** Reads the booking again, on a new connection, before it tells the guest that it did not work. */
class LookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = try {
        BookingDesk(database).cancel(id)
    } catch (_: SQLException) {
        if (status(id) == "cancelled") "cancelled" else "That did not work. $id is not cancelled."
    }

    fun status(id: String): String = BookingDesk(database).status(id)
}

/** Tells the guest that all is well whatever the database throws. */
class HidingDesk(private val database: DataSource) {
    fun cancel(id: String): String {
        runCatching { BookingDesk(database).cancel(id) }
        return "cancelled"
    }

    fun status(id: String): String = BookingDesk(database).status(id)
}

/** Notes each request in the database, and which bookings are cancelled in memory alone. */
class RememberingDesk(private val database: DataSource) {
    private val cancelled = mutableSetOf<String>()

    fun cancel(id: String): String {
        database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
        cancelled += id
        return "cancelled"
    }

    fun status(id: String): String = if (id in cancelled) "cancelled" else database.connection.use { it.statusOf(id) } ?: "unknown"
}

fun <T> DataSource.transaction(work: (Connection) -> T): T = connection.use { connection ->
    connection.autoCommit = false
    try {
        work(connection).also { connection.commit() }
    } catch (failure: Exception) {
        connection.rollback()
        throw failure
    }
}

fun Connection.run(sql: String, id: String): Int = prepareStatement(sql).use {
    it.setString(1, id)
    it.executeUpdate()
}

fun Connection.statusOf(id: String): String? = prepareStatement("SELECT status FROM bookings WHERE id = ?").use {
    it.setString(1, id)
    it.executeQuery().use { row -> if (row.next()) row.getString(1) else null }
}
