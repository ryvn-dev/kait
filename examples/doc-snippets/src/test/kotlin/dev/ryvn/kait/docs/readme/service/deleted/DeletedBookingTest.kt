@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.service.deleted

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.docs.readme.service.BookingDeskTest
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** The lines that README.md, docs/quickstart.md and site/home.md show of the test they begin with, before the repair and after it. */
class DeletedBookingTest {
    @Test
    fun `the desk that deletes the row is found with the report the pages show`() = runTest {
        val report = assertFailsWith<AssertionError> {
            verifyEffects(app = { BookingDesk(stopping(kept { newDatabase() })) }) {
                call("cancel") { it.cancel("b1") }
            }
        }.message.orEmpty()
        assertContains(report, "verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told.")
        assertContains(
            report,
            """
              1. The caller calls "cancel".
              2. The database carries out commit#1 (DELETE FROM bookings).
              3. The process stops right after commit#1 [stop-after@commit#1].
              4. A new process starts.
              5. The caller calls "cancel" again.
              6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
              7. "cancel" returns "There is no booking b1.".
            """.replaceIndent("  "),
        )
    }

    @Test
    fun `the repaired desk passes with the lines the pages show`() {
        val printed = ByteArrayOutputStream()
        val before = System.out
        System.setOut(PrintStream(printed, true))
        try {
            BookingDeskTest().`a guest who cancels is told so wherever the service stops`()
        } finally {
            System.setOut(before)
        }
        assertContains(printed.toString(), "Without a fault the commits were: commit#1 (UPDATE bookings).")
        assertContains(printed.toString(), "verifyEffects: no counterexample found in 26 histories of these kinds:")
    }

    private fun newDatabase() = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("desk", ".db")}"
        connection.use { connection ->
            connection.createStatement().executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT)")
            connection.createStatement().executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
        }
    }
}
