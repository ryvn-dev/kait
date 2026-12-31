@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.StoppingDriver
import dev.ryvn.kait.test.verifyEffects
import kotlinx.coroutines.test.runTest
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

// region test
class UrlDeskTest {
    private val stoppingDriver = StoppingDriver()
    private val usualDrivers = DriverManager.getDrivers().toList()

    @BeforeTest
    fun useStoppingDriver() {
        usualDrivers.forEach { DriverManager.deregisterDriver(it) }
        DriverManager.registerDriver(stoppingDriver)
    }

    @AfterTest
    fun useUsualDrivers() {
        DriverManager.deregisterDriver(stoppingDriver)
        usualDrivers.forEach { DriverManager.registerDriver(it) }
    }

    @Test
    fun `a guest who cancels is told so wherever the desk stops`() = runTest {
        verifyEffects(app = { UrlDesk(kept { newDatabase() }) }) {
            call("cancel") { it.cancel("b1") }
        }
    }
    // endregion

    @Test
    fun `a desk that deletes the booking is found`() = runTest {
        val report = assertFailsWith<AssertionError> {
            verifyEffects(app = { UrlDesk(kept { newDatabase() }, "DELETE FROM bookings WHERE id = ?") }) { call("cancel") { it.cancel("b1") } }
        }.message.orEmpty()
        assertContains(report, "Found: The process stopped right after commit#1 (DELETE FROM bookings).")
    }

    // region database
    private fun newDatabase(): String {
        val url = "jdbc:sqlite:${File.createTempFile("desk", ".db").apply { deleteOnExit() }}"
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
                it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            }
        }
        return url
    }
}
// endregion

/** A desk that has only the URL of its database, and cancels with the statement [cancel]. */
class UrlDesk(private val url: String, private val cancel: String = "UPDATE bookings SET status = 'cancelled' WHERE id = ?") {
    fun cancel(id: String): String = DriverManager.getConnection(url).use { connection ->
        val changed = connection.prepareStatement(cancel).use {
            it.setString(1, id)
            it.executeUpdate()
        }
        if (changed == 1) "cancelled" else throw NoSuchElementException("there is no booking $id")
    }
}
