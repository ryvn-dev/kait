@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.runBlocking
import java.io.PrintWriter
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A pool with [places] that lives through every stop, as the pool of a framework that keeps running does. It asks a connection that
 * comes back what any pool asks: it rolls back, and keeps the connection only if it says that it is valid. A connection that
 * fails or is not valid is closed and its place is free again.
 */
private class BoundedPool(private val url: String, private val places: Int, private val keepsIdle: Boolean) : DataSource {
    private val driver = Class.forName("dev.ryvn.kait.test.StoppingDriver").getDeclaredConstructor().newInstance() as java.sql.Driver
    private val idle = ArrayDeque<Connection>()
    val opened = mutableListOf<Connection>()
    var inUse = 0
        private set
    var most = 0
        private set
    var dropped = 0
        private set

    override fun getConnection(): Connection {
        if (inUse == places) throw SQLException("The pool has no connection left: all $places are in use.")
        inUse++
        most = maxOf(most, inUse)
        val raw = try {
            valid() ?: driver.connect(url, Properties())!!.also { opened += it }
        } catch (failed: SQLException) {
            inUse--
            throw failed
        }
        return object : Connection by raw {
            private var back = false

            override fun close() {
                if (back) return
                back = true
                takeBack(raw)
            }
        }
    }

    /** An idle connection that still answers, or none: one that does not is dropped. */
    private fun valid(): Connection? {
        while (true) {
            val next = idle.removeFirstOrNull() ?: return null
            if (!next.isClosed && next.isValid(1)) return next
            drop(next)
        }
    }

    private fun takeBack(raw: Connection) {
        inUse--
        val alive = try {
            if (!raw.isClosed && !raw.autoCommit) raw.rollback()
            !raw.isClosed && raw.isValid(1)
        } catch (_: SQLException) {
            false
        }
        if (alive && keepsIdle) idle += raw else drop(raw)
    }

    private fun drop(raw: Connection) {
        dropped++
        raw.close()
    }

    override fun getConnection(user: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?): Unit = Unit
    override fun setLoginTimeout(seconds: Int): Unit = Unit
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = error("none")
    override fun <T : Any?> unwrap(type: Class<T>): T = error("none")
    override fun isWrapperFor(type: Class<*>): Boolean = false
}

/** A pool of a framework that keeps running takes back what a stopped process had, however many stops are played. */
class PooledStopsTest {
    private val file = Files.createTempFile("desk", ".db").toFile().apply { deleteOnExit() }
    private val url = "jdbc:sqlite:$file"

    private fun fill(database: DataSource): String = database.connection.use { connection ->
        connection.createStatement().use {
            it.executeUpdate("DROP TABLE IF EXISTS bookings")
            it.executeUpdate("CREATE TABLE bookings (id TEXT PRIMARY KEY, status TEXT NOT NULL)")
            it.executeUpdate("INSERT INTO bookings VALUES ('b1', 'booked')")
            it.executeUpdate("INSERT INTO bookings VALUES ('b2', 'booked')")
        }
        "filled"
    }

    private fun <A> search(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String = runBlocking {
        var report = ""
        verifyEffectsIn(app, print = { report += it }, replayVariable = null, scenario = scenario)
        report
    }

    private fun stopsOf(report: String): Int = Regex("(\\d+) x stop-").findAll(report).sumOf { it.groupValues[1].toInt() }

    private fun passesWith(pool: BoundedPool): String {
        val report = search({ kept { fill(pool) }; BookingDesk(pool) }) {
            call("first") { it.cancel("b1") }
            call("second") { it.cancel("b2") }
        }
        assertContains(report, "no counterexample found")
        assertTrue(stopsOf(report) > 2, report)
        assertEquals(0, pool.inUse, "a place of the pool is still taken after the search")
        return report
    }

    @Test
    fun `more stops than a pool has places do not starve a pool that opens a connection for each use`() {
        val pool = BoundedPool(url, places = 2, keepsIdle = false)
        passesWith(pool)
        assertEquals(1, pool.most)
        assertEquals(pool.opened.size, pool.dropped)
    }

    @Test
    fun `more stops than a pool has places do not starve a pool that keeps the connections that are valid`() {
        val pool = BoundedPool(url, places = 2, keepsIdle = true)
        passesWith(pool)
        assertTrue(pool.dropped > 2, "the pool dropped ${pool.dropped} connections")
    }

    @Test
    fun `the connection of a stopped process answers a pool as a closed connection does`() {
        val pool = BoundedPool(url, places = 2, keepsIdle = false)
        passesWith(pool)
        assertTrue(pool.opened.size > 2)
        for (connection in pool.opened) {
            assertTrue(connection.isClosed)
            assertFalse(connection.isValid(1))
            connection.close()
        }
    }
}
