@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.service

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.File
import kotlin.test.Test

class BookingDeskTest {
    @Test
    fun `a guest who cancels is told so wherever the service stops`() = runTest {
        verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
        }
    }

    private fun newDatabase() = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("desk", ".db")}"
        connection.use { connection ->
            connection.createStatement().executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT)")
            connection.createStatement().executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
        }
    }
}
