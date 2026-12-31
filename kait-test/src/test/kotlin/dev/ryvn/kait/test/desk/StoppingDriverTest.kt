@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StoppingDriver
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.runBlocking
import java.io.PrintWriter
import java.nio.file.Files
import java.sql.Connection
import java.sql.Driver
import java.sql.DriverAction
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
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

    // ---- A service that calls DriverManager itself ----

    /** Connections as a service opens them that has only the URL. */
    private val opened: DataSource = object : DataSource by configured() {
        override fun getConnection(): Connection = DriverManager.getConnection(url)
    }

    /** Runs [test] with [drivers] registered, in this order, in place of all that are, and puts those back. */
    private fun <T> withDrivers(vararg drivers: Driver, test: () -> T): T {
        val usual = DriverManager.getDrivers().toList()
        usual.forEach { DriverManager.deregisterDriver(it) }
        drivers.forEach { DriverManager.registerDriver(it) }
        try {
            return test()
        } finally {
            drivers.forEach { DriverManager.deregisterDriver(it) }
            usual.forEach { DriverManager.registerDriver(it) }
        }
    }

    /** How often a [LingeringDesk] asked for a connection after its process had stopped, and how many it got. */
    private val asked = AtomicInteger()
    private val got = AtomicInteger()

    /** Asks for a new connection when the process has stopped, as a `catch` that repairs something does; [stopped] runs before that. */
    private inner class LingeringDesk(private val stopped: () -> Unit = {}) {
        fun cancel(id: String): String = try {
            BookingDesk(opened).cancel(id)
        } catch (failure: SQLException) {
            if (failure.cause is ProcessStopped) {
                stopped()
                asked.incrementAndGet()
                runCatching { opened.connection.close() }.onSuccess { got.incrementAndGet() }
            }
            throw failure
        }
    }

    private val drivers get() = DriverManager.getDrivers().toList()

    @Test
    fun `a service that calls DriverManager is stopped and its connections break while the drivers are replaced`() {
        val before = drivers
        StoppingDriver.replaceDrivers().use {
            assertTrue(drivers.single() is StoppingDriver)
            val deleting = found({ kept { fill(opened) }; DeletingDesk(opened) }) { call("cancel") { it.cancel("b1") } }
            assertContains(deleting, "Found: The process stopped right after commit#1 (DELETE FROM bookings).")
            val blaming = found({ kept { fill(opened) }; BlamingDesk(opened) }) { call("cancel") { it.cancel("b1") } }
            assertContains(blaming.lines().first(), "lost@commit#1")
            val right = search({ kept { fill(opened) }; BookingDesk(opened) }) {
                call("cancel") { it.cancel("b1") }
                invariant("a booking keeps its row") { assertTrue(BookingDesk(opened).status("b1") in setOf("booked", "cancelled")) }
            }
            assertContains(right, "Stopped before and after each commit (1), and after each answer (1)")
        }
        assertEquals(before, drivers)
        assertEquals("cancelled", BookingDesk(opened).status("b1"))
    }

    @Test
    fun `the former drivers are back in their order after a test that throws, and closing twice changes nothing`() {
        val own = DriverManager.getDriver(url)
        withDrivers(OwnDriver("jdbc:first:", own), own, OwnDriver("jdbc:last:", own)) {
            val before = drivers
            assertEquals(3, before.size)
            assertFailsWith<IllegalArgumentException> { StoppingDriver.replaceDrivers().use { throw IllegalArgumentException("the test") } }
            assertEquals(before, drivers)

            val replaced = StoppingDriver.replaceDrivers()
            replaced.close()
            StoppingDriver.replaceDrivers().use {
                replaced.close()
                assertTrue(drivers.single() is StoppingDriver, "one that is closed again takes nothing from the next")
            }
            assertEquals(before, drivers)
        }
    }

    @Test
    fun `the drivers are not replaced twice at a time`() {
        val before = drivers
        StoppingDriver.replaceDrivers().use {
            val refused = assertFailsWith<IllegalStateException> { StoppingDriver.replaceDrivers() }.message.orEmpty()
            assertTrue(refused.startsWith("StoppingDriver.replaceDrivers() was called before, and what it returned is not closed yet. Close it at the end of each test"), refused)
            assertTrue(drivers.single() is StoppingDriver, "the first goes on")
        }
        assertEquals(before, drivers)
        StoppingDriver.replaceDrivers().close()
    }

    /** A driver that only a line of the application registers: no file of the class path names it. */
    private class OwnDriver(private val prefix: String, private val driver: Driver) : Driver by driver {
        override fun acceptsURL(url: String): Boolean = url.startsWith(prefix)
        override fun connect(url: String, info: Properties): Connection? = if (acceptsURL(url)) driver.connect(url.replace(prefix, "jdbc:sqlite:"), info) else null
    }

    @Test
    fun `a driver that the application registered itself still opens the connections while it is replaced`() {
        val own = OwnDriver("jdbc:own:", DriverManager.getDriver(url))
        val database: DataSource = object : DataSource by configured() {
            override fun getConnection(): Connection = DriverManager.getConnection("jdbc:own:$file")
        }
        withDrivers(own) {
            val report = StoppingDriver.replaceDrivers().use {
                found({ kept { fill(database) }; DeletingDesk(database) }) { call("cancel") { it.cancel("b1") } }
            }
            assertContains(report, "right after commit#1 (DELETE FROM bookings)")
            assertEquals(listOf<Driver>(own), drivers)
        }
    }

    @Test
    fun `a stopped service that asks for a connection gets none while the drivers are replaced`() {
        StoppingDriver.replaceDrivers().use {
            search({ kept { fill(opened) }; LingeringDesk() }) { call("cancel") { it.cancel("b1") } }
        }
        assertTrue(asked.get() > 0, "no stopped service asked")
        assertEquals(0, got.get())
    }

    @Test
    fun `a driver that is registered while the drivers are replaced opens a connection for a stopped service, and the search fails`() {
        val before = drivers
        val own = OwnDriver("jdbc:sqlite:", DriverManager.getDriver(url))
        try {
            StoppingDriver.replaceDrivers().use {
                val report = found({ kept { fill(opened) }; LingeringDesk(stopped = { DriverManager.registerDriver(own) }) }) { call("cancel") { it.cancel("b1") } }
                assertTrue(got.get() > 0, "DriverManager goes on to the next driver when one refuses")
                assertContains(report, "verifyEffects cannot search: the driver ${OwnDriver::class.java.name} is registered with DriverManager beside StoppingDriver.")
                assertContains(report, "this driver was registered since, by DriverManager.registerDriver(...) or by a driver class that was loaded only then")
            }
            assertEquals(before + own, drivers, "what the service registered stays")
        } finally {
            DriverManager.deregisterDriver(own)
        }
        assertEquals(before, drivers)
    }

    @Test
    fun `a pool that names the driver is searched whatever is registered with DriverManager`() {
        val own = DriverManager.getDriver(url)
        val database = configured()
        val report = withDrivers(StoppingDriver(), own) {
            search({ kept { fill(database) }; BookingDesk(database) }) { call("cancel") { it.cancel("b1") } }
        }
        assertContains(report, "no counterexample found")
        assertContains(report, "Stopped before and after each commit (1), and after each answer (1)")
    }

    @Test
    fun `when drivers cannot be taken out all former ones stay registered and the next call can replace them`() {
        val own = DriverManager.getDriver(url)
        val (first, second, third, fourth) = listOf("first", "second", "third", "fourth").map { OwnDriver("jdbc:$it:", own) }
        var refusing = true
        fun refusal(why: String) = DriverAction { if (refusing) throw IllegalStateException(why) }
        withDrivers(first) {
            try {
                DriverManager.registerDriver(second, refusal("second stays"))
                DriverManager.registerDriver(third)
                DriverManager.registerDriver(fourth, refusal("fourth stays"))

                val refused = assertFailsWith<IllegalStateException> { StoppingDriver.replaceDrivers() }
                assertEquals("second stays", refused.message)
                assertEquals(listOf<String?>("fourth stays"), refused.suppressed.map { it.message })
                assertEquals(listOf<Driver>(second, fourth, first, third), drivers, "those that did not go are in front, the others in their order")

                refusing = false
                StoppingDriver.replaceDrivers().use { assertTrue(drivers.single() is StoppingDriver) }
                assertEquals(4, drivers.size)
            } finally {
                refusing = false
                listOf(second, third, fourth).forEach { DriverManager.deregisterDriver(it) }
            }
        }
    }

    @Test
    fun `closing puts the former drivers back also when a driver registered meanwhile cannot be taken out`() {
        val before = drivers
        val own = OwnDriver("jdbc:own:", DriverManager.getDriver(url))
        var refusing = true
        try {
            val replaced = StoppingDriver.replaceDrivers()
            DriverManager.registerDriver(own) { if (refusing) throw IllegalStateException("own stays") }

            assertEquals("own stays", assertFailsWith<IllegalStateException> { replaced.close() }.message)
            assertEquals(listOf(own) + before, drivers)

            refusing = false
            StoppingDriver.replaceDrivers().close()
            replaced.close()
            assertEquals(listOf(own) + before, drivers)
        } finally {
            refusing = false
            DriverManager.deregisterDriver(own)
        }
    }

    @Test
    fun `a driver of the database beside one that a test registered by hand fails the search in either order`() {
        val own = DriverManager.getDriver(url)
        fun report(vararg drivers: Driver): String = withDrivers(*drivers) {
            found({ kept { fill(opened) }; BookingDesk(opened) }) { call("cancel") { it.cancel("b1") } }
        }
        assertContains(report(StoppingDriver(), own), "cannot search: the driver ${own.javaClass.name} is registered with DriverManager beside StoppingDriver.")
        assertContains(report(own, StoppingDriver()), "verifyEffects cannot search: there is nothing to stop at")

        val other = withDrivers(StoppingDriver(), OwnDriver("jdbc:other:", own)) {
            search({ kept { fill(opened) }; BookingDesk(opened) }) { call("cancel") { it.cancel("b1") } }
        }
        assertContains(other, "no counterexample found", message = "a driver of another database opens nothing here")
    }

    @Test
    fun `it offers the properties of the driver that takes the URL`() {
        val own = DriverManager.getDriver(url).getPropertyInfo(url, Properties()).map { it.name }
        assertTrue("journal_mode" in own, "$own")
        assertEquals(own, StoppingDriver().getPropertyInfo(url, Properties()).map { it.name })
        assertEquals(emptyList(), StoppingDriver().getPropertyInfo("postgresql://localhost/desk", null).toList())
    }
}
