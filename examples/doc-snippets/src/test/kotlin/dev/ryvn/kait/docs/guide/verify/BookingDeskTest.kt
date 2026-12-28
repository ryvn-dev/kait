@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test

// region test
class BookingDeskTest {
    @Test
    fun `a guest who cancels is told so wherever the desk stops`() = runTest {
        verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
    }

    private fun newDatabase(): DataSource {
        val file = File.createTempFile("desk", ".db").apply { deleteOnExit() }
        val database = SQLiteDataSource().apply { url = "jdbc:sqlite:$file" }
        database.connection.use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
                it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            }
        }
        return database
    }
}
// endregion
