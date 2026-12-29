package dev.ryvn.kait.docs.readme.service

import javax.sql.DataSource

class BookingDesk(private val database: DataSource) {
    fun cancel(id: String): String = database.connection.use { connection ->
        val statement = connection.prepareStatement("UPDATE bookings SET status = 'cancelled' WHERE id = ?")
        statement.setString(1, id)
        if (statement.executeUpdate() == 1) "Booking $id is cancelled." else "There is no booking $id."
    }
}
