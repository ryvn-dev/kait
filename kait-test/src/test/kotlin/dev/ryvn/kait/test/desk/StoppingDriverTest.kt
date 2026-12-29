@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.StoppingDriver
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.runBlocking
import java.io.PrintWriter
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a framework makes of its configuration: it instantiates the driver class by its name, and calls it with the URL as it is. */
private class ConfiguredSource(private val url: String, driverClass: String, private val pooled: Boolean) : DataSource {
    private val driver = Class.forName(driverClass).getDeclaredConstructor().newInstance() as java.sql.Driver
    private var idle: Connection? = null

    /** A pool of one connection, which it takes back in place of closing it. */
    override fun getConnection(): Connection {
        if (!pooled) return open()
        val connection = idle ?: open().also { idle = it }
        return object : Connection by connection {
            override fun close() = Unit
        }
    }

    private fun open(): Connection = driver.connect(url, Properties())!!

    override fun getConnection(user: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?): Unit = Unit
    override fun setLoginTimeout(seconds: Int): Unit = Unit
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = error("none")
    override fun <T : Any?> unwrap(type: Class<T>): T = error("none")
    override fun isWrapperFor(type: Class<*>): Boolean = false
}

/** A service on a framework that opens its connections with the driver class of the configuration, and that hears of no search. */
class StoppingDriverTest {
    private val file = Files.createTempFile("desk", ".db").toFile().apply { deleteOnExit() }
    private val url = "jdbc:sqlite:$file"

    private fun configured(pooled: Boolean = false): DataSource = ConfiguredSource(url, "dev.ryvn.kait.test.StoppingDriver", pooled)

    /** The rows a history begins with. */
    private fun fill(database: DataSource): String = database.connection.use { connection ->
        connection.createStatement().use {
            it.executeUpdate("DROP TABLE IF EXISTS bookings")
            it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
            it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
        }
        "filled"
    }

    private fun <A> search(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String = runBlocking {
        var report = ""
        verifyEffectsIn(app, print = { report += it }, replayVariable = null, scenario = scenario)
        report
    }

    private fun <A> found(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String =
        assertFailsWith<AssertionError> { search(app, scenario) }.message.orEmpty()

    @Test
    fun `a service that keeps running is stopped at each commit of the driver`() {
        val database = configured()
        val report = found({ kept { fill(database) }; DeletingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "Found: The process stopped right after commit#1 (DELETE FROM bookings).")
        assertContains(report, "stop-after@commit#1")
    }

    @Test
    fun `a connection of the driver breaks at a commit while the service goes on`() {
        val database = configured()
        val report = found({ kept { fill(database) }; BlamingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report.lines().first(), "lost@commit#1")
    }

    @Test
    fun `a desk that is right passes and what kept commits is no point to stop at`() {
        val database = configured()
        val report = search({ kept { fill(database) }; BookingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "no counterexample found")
        assertContains(report, "Stopped before and after each commit (1), and after each answer (1)")
    }

    @Test
    fun `a pool that is made for each process is searched`() {
        val report = found({ kept { fill(configured()) }; DeletingDesk(configured(pooled = true)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "right after commit#1 (DELETE FROM bookings)")
    }

    @Test
    fun `a pool from before the search is refused with what to do`() {
        val database = configured(pooled = true)
        fill(database)
        val report = found({ BookingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "verifyEffects cannot search: the service uses a connection that a pool opened before this search began")
        assertContains(report, "quarkus.datasource.jdbc.pooling-enabled=false")
        assertFalse("no counterexample" in report, report)
    }

    @Test
    fun `a host that hides the refusal of an old connection does not hide it from the search`() {
        val database = configured(pooled = true)
        fill(database)
        val report = found({ WrappingHost(OnToolFailure.TellTheModel, BookingDesk(database)::cancel) }) { call("chat") { it.chat("Please cancel b1") } }
        assertContains(report, "a pool opened before this search began")
    }

    @Test
    fun `a pool that outlives a stop is told to be turned off`() {
        fill(configured())
        val database = configured(pooled = true)
        val report = found({ BookingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "after a stop the application still uses the database of the process that stopped")
        assertContains(report, "a pool outlived the stop")
    }

    @Test
    fun `outside a search it opens plain connections and works again after one`() {
        val database = configured()
        search({ kept { fill(database) }; BookingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        assertEquals("cancelled", BookingDesk(database).status("b1"))
        fill(database)
        assertEquals("booked", BookingDesk(database).status("b1"))
    }

    @Test
    fun `two searches at the same time are refused`() {
        val database = configured()
        fill(database)
        val report = found({ BookingDesk(database) }) {
            call("cancel") {
                val other = found({ BookingDesk(database) }) { call("look") { desk -> desk.status("b1") } }
                assertContains(other, "two searches run at the same time in this JVM")
                it.cancel("b1")
            }
        }
        assertContains(report, "two searches run at the same time in this JVM")
    }

    @Test
    fun `it takes part in no connection that does not name it`() {
        assertTrue(DriverManager.getDrivers().asSequence().none { it is StoppingDriver })
        assertNull(StoppingDriver().connect("postgresql://localhost/desk", null))
        val refused = assertFailsWith<SQLException> { StoppingDriver().connect("jdbc:nobody://localhost/desk?password=secret", null) }
        assertContains(refused.message.orEmpty(), "no driver on the class path takes it")
        assertFalse("secret" in refused.message.orEmpty())
    }

    @Test
    fun `it offers the properties of the driver that takes the URL`() {
        val own = DriverManager.getDriver(url).getPropertyInfo(url, Properties()).map { it.name }
        assertTrue("journal_mode" in own, "$own")
        assertEquals(own, StoppingDriver().getPropertyInfo(url, Properties()).map { it.name })
        assertEquals(emptyList(), StoppingDriver().getPropertyInfo("postgresql://localhost/desk", null).toList())
    }
}
