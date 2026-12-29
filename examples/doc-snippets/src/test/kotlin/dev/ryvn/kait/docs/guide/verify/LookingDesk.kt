package dev.ryvn.kait.docs.guide.verify

import java.sql.SQLException
import javax.sql.DataSource

// region desk
class LookingDesk(private val database: DataSource) {
    private val desk = BookingDesk(database)

    fun cancel(id: String): String = try {
        desk.cancel(id)
    } catch (failure: SQLException) {
        // The commit may have gone through all the same: the row knows.
        if (desk.status(id) == "cancelled") "cancelled" else throw failure
    }
}
// endregion

/** The same desk, but it takes every exception for a "no". */
class BlamingDesk(private val database: DataSource) {
    fun cancel(id: String): String = try {
        BookingDesk(database).cancel(id)
    } catch (_: SQLException) {
        "That did not work. $id is not cancelled."
    }
}
