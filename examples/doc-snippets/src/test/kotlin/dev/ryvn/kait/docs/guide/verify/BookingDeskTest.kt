@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import org.sqlite.SQLiteDataSource
import java.io.File
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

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

/** The desk whose second answer is another one and as true, and the two that catch what the database throws. */
class FrankDeskTest {
    @Test
    fun `a desk that takes an exception for a no is found and one that reads the row again passes`() = runTest {
        val report = assertFailsWith<AssertionError> {
            verifyEffects(app = { BlamingDesk(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
        }.message.orEmpty()
        assertContains(
            report,
            "Found: The answer to commit#1 (UPDATE bookings) was lost. After that \"cancel\" was told \"That did not work. b1 is not cancelled.\". " +
                "Without a fault it is told \"cancelled\".",
        )
        verifyEffects(app = { LookingDesk(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
    }

    @Test
    fun `another answer is a finding until the test says that it is as true`() = runTest {
        val report = assertFailsWith<AssertionError> {
            verifyEffects(app = { FrankDesk(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
        }.message.orEmpty()
        assertContains(
            report,
            "Only if both answers are true, say so in the scenario, and the search takes them for the same: " +
                "sameAnswer(\"cancel\") { _, repeat -> repeat == \"Booking b1 was already cancelled.\" }",
        )
        // region same-answer
        verifyEffects(app = { FrankDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }
        }
        // endregion
    }

    private fun newDatabase(): DataSource = SQLiteDataSource().apply {
        url = "jdbc:sqlite:${File.createTempFile("desk", ".db").apply { deleteOnExit() }}"
        connection.use {
            it.createStatement().use { row ->
                row.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
                row.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            }
        }
    }
}
