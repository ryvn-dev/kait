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
import kotlin.test.assertEquals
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
        for (page in listOf("README.md", "docs/quickstart.md", "site/home.md")) {
            val shown = shownIn(page, "  1. The caller calls \"cancel\".")
            val (steps, head) = shown.partition { it.startsWith("  ") }
            assertContains(report, steps.joinToString("\n", "\n", "\n"), message = page)
            head.forEach { assertContains(report, it.removeSuffix(" [...]"), message = page) }
        }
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
        val report = printed.toString().lines()
        val shown = shownIn("docs/quickstart.md", "Without a fault the commits were: commit#1 (UPDATE bookings).")
        assertContains(shown.last(), "no counterexample found in")
        assertEquals(shown, report.filter { it in shown }, "docs/quickstart.md")
    }

    /** The lines of the one block of [page] that has the line [holding], without what stands for lines left out. */
    private fun shownIn(page: String, holding: String): List<String> =
        File("../../$page").readText().split("```").map { it.lines().drop(1) }.single { holding in it }.filter { it.isNotBlank() && it != "[...]" }

    private fun newDatabase() = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("desk", ".db")}"
        connection.use { connection ->
            connection.createStatement().executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT)")
            connection.createStatement().executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
        }
    }
}
