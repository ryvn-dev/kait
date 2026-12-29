@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.CommitWatch
import dev.ryvn.kait.test.brokenConnection
import dev.ryvn.kait.test.CountedDatabase
import dev.ryvn.kait.test.CountedRows
import dev.ryvn.kait.test.ProcessLife
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.SqlWork
import dev.ryvn.kait.test.StoppedDatabase
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What counts as a commit of a data source, and what is left of a process that stopped at one. */
class StoppingDataSourceTest {
    /**
     * The rows each commit added, for one process that stops just before commit [before] or right after commit [after], or whose
     * connection breaks before commit [unsent] or after commit [lost].
     */
    private class Watched(
        source: DataSource,
        private val before: Int = 0,
        private val after: Int = 0,
        private val unsent: Int = 0,
        private val lost: Int = 0,
    ) : CommitWatch {
        val process = ProcessLife { it }
        val commits = mutableListOf<List<String>>()
        val database = CountedDatabase(source, CountedRows("SELECT id FROM requests", source), this, process, every = true).dataSource()

        /** What each commit says that it did. */
        val works = mutableListOf<String>()
        val refusals = mutableListOf<String>()
        private var came = 0

        override fun commit(keys: List<String>, carryOut: () -> Unit): Unit = error("each commit here is a stop point")

        override fun refused(sql: String?, error: SQLException) {
            refusals += "$sql"
        }

        override fun stopPoint(work: SqlWork, database: String?, carryOut: () -> List<String>) {
            if (commits.size + 1 == before) process.stopNow("It stopped before a commit")
            if (++came == unsent) throw brokenConnection()
            commits += carryOut()
            works += "$work"
            if (commits.size == after) process.stopNow("It stopped after a commit")
            if (came == lost) throw brokenConnection()
        }
    }

    private fun Connection.note(id: String): Int = run("INSERT INTO requests (id) VALUES (?)", id)

    private fun Connection.sql(text: String): Boolean = createStatement().use { it.execute(text) }

    @Test
    fun `a transaction is one commit and a rolled back one is none`() {
        val source = newDatabase()
        val desk = Watched(source)
        desk.database.transaction { it.note("a"); it.note("b") }
        assertFailsWith<IllegalStateException> { desk.database.transaction { it.note("c"); error("a later line failed") } }
        assertEquals(listOf(listOf("a", "b")), desk.commits)
        assertEquals(listOf("a", "b"), source.requests())
    }

    @Test
    fun `turning auto-commit on commits what is open and nothing when nothing is`() {
        val desk = Watched(newDatabase())
        desk.database.connection.use {
            it.autoCommit = false
            it.autoCommit = true
            assertEquals(emptyList(), desk.commits)
            it.autoCommit = false
            it.note("a")
            it.autoCommit = true
        }
        assertEquals(listOf(listOf("a")), desk.commits)
    }

    @Test
    fun `in auto-commit mode each change is a commit and a read is none`() {
        val desk = Watched(newDatabase())
        desk.database.connection.use { connection ->
            connection.note("a")
            assertEquals("booked", connection.statusOf("b1"))
            connection.sql("SELECT id FROM requests")
            connection.sql("WITH one AS (SELECT 1) SELECT * FROM one")
            connection.sql("-- a change with no new row\nUPDATE bookings SET status = 'cancelled'")
            connection.sql("WITH one AS (SELECT 'b' AS id) INSERT INTO requests SELECT id FROM one")
        }
        assertEquals(listOf(listOf("a"), emptyList(), listOf("b")), desk.commits)
        assertEquals(listOf("INSERT INTO requests", "UPDATE bookings", "INSERT INTO requests"), desk.works)
    }

    @Test
    fun `a commit names what it changed since the one before and marks a change of no row`() {
        val desk = Watched(newDatabase())
        desk.database.connection.use { connection ->
            connection.autoCommit = false
            connection.note("a")
            connection.sql("UPDATE bookings SET status = 'x'")
            connection.rollback()
            connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", "b1")
            connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", "nobody")
            connection.commit()
            connection.run("DELETE FROM bookings WHERE id = ?", "nobody")
            connection.commit()
            connection.statusOf("b1")
            connection.commit()
            connection.createStatement().use { it.addBatch("INSERT INTO requests VALUES ('b')"); it.addBatch("DELETE FROM bookings"); it.executeBatch() }
            connection.commit()
        }
        assertEquals(listOf("UPDATE bookings", "DELETE FROM bookings: 0 rows", "only reads", "INSERT INTO requests, DELETE FROM bookings"), desk.works)
    }

    @Test
    fun `a statement that the database refuses is told and is no commit`() {
        val desk = Watched(newDatabase())
        desk.database.connection.use { connection ->
            assertFailsWith<SQLException> { connection.sql("SELECT nothing FROM nowhere") }
            connection.autoCommit = false
            assertFailsWith<SQLException> { connection.sql("INSERT INTO bookings VALUES ('b1', 'again')") }
        }
        assertEquals(listOf("SELECT nothing FROM nowhere", "INSERT INTO bookings VALUES ('b1', 'again')"), desk.refusals)
        assertEquals(emptyList(), desk.commits)
    }

    @Test
    fun `a transaction that SQL begins is one commit at its end`() {
        val source = newDatabase()
        val desk = Watched(source, after = 1)
        val connection = desk.database.connection
        connection.sql("BEGIN IMMEDIATE")
        connection.note("a")
        connection.sql("ROLLBACK")
        connection.sql("BEGIN")
        connection.note("b")
        connection.note("c")
        assertEquals(emptyList(), desk.commits)
        assertFailsWith<StoppedDatabase> { connection.sql("COMMIT") }
        assertEquals(listOf(listOf("b", "c")), desk.commits)
        assertEquals(listOf("b", "c"), source.requests())
    }

    @Test
    fun `a batch is one commit in auto-commit mode and part of its transaction otherwise`() {
        fun Connection.noteAll(vararg ids: String) = prepareStatement("INSERT INTO requests (id) VALUES (?)").use { statement ->
            ids.forEach { statement.setString(1, it); statement.addBatch() }
            statement.executeBatch()
        }
        val source = newDatabase()
        val desk = Watched(source, after = 2)
        desk.database.connection.use { it.noteAll("a", "b") }
        assertFailsWith<StoppedDatabase> { desk.database.transaction { it.noteAll("c", "d"); it.note("e") } }
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d", "e")), desk.commits)
        assertEquals(listOf("a", "b", "c", "d", "e"), source.requests())
    }

    @Test
    fun `a stop before a commit leaves what was committed and a stop after it leaves the change too`() {
        for ((before, after, left) in listOf(Triple(2, 0, listOf("a")), Triple(0, 2, listOf("a", "b")))) {
            val source = newDatabase()
            val desk = Watched(source, before, after)
            desk.database.connection.use { it.note("a") }
            assertFailsWith<StoppedDatabase> { desk.database.transaction { it.note("b") } }
            assertEquals(left, source.requests())
        }
    }

    @Test
    fun `everything a stopped process still does is refused`() {
        val source = newDatabase()
        val desk = Watched(source, after = 1)
        val open = desk.database.connection
        val prepared = open.prepareStatement("INSERT INTO requests (id) VALUES ('later')")
        assertFailsWith<StoppedDatabase> { desk.database.connection.use { it.note("a") } }

        assertFailsWith<StoppedDatabase> { desk.database.connection }
        assertFailsWith<StoppedDatabase> { open.note("b") }
        assertFailsWith<StoppedDatabase> { prepared.executeUpdate() }
        assertFailsWith<StoppedDatabase> { open.commit() }
        assertFailsWith<StoppedDatabase> { open.autoCommit = false }
        assertTrue(open.isClosed)
        assertFalse(open.isValid(1))
        open.rollback()
        prepared.close()
        open.close()
        assertEquals(listOf("a"), source.requests())
    }

    @Test
    fun `the refusal reads as a lost connection and in the end a loop that tries again is broken off`() {
        val desk = Watched(newDatabase(), after = 1)
        val lost = assertFailsWith<SQLException> { desk.database.connection.use { it.note("a") } }
        assertEquals("08006", lost.sqlState)
        assertEquals("It stopped after a commit", assertIs<ProcessStopped>(lost.cause).message)
        assertFailsWith<ProcessStopped> {
            while (true) {
                try {
                    desk.database.connection
                } catch (again: SQLException) {
                    continue
                }
            }
        }
    }

    /** Each way to commit the row "a". */
    private val waysToCommit: List<Connection.() -> Unit> = listOf(
        { autoCommit = false; note("a"); commit() },
        { autoCommit = false; note("a"); autoCommit = true },
        { note("a") },
        { sql("BEGIN"); note("a"); sql("COMMIT") },
    )

    @Test
    fun `a commit whose answer is lost is stored and one that did not arrive is not and both say the same`() {
        for ((way, commitIt) in waysToCommit.withIndex()) for (arrives in listOf(true, false)) {
            val source = newDatabase()
            val desk = if (arrives) Watched(source, lost = 1) else Watched(source, unsent = 1)
            val connection = desk.database.connection
            val lost = assertFailsWith<SQLException>("way $way") { connection.commitIt() }
            assertEquals("The connection to the database broke during the commit. 08006", "${lost.message} ${lost.sqlState}")
            assertEquals(if (arrives) listOf("a") else emptyList(), source.requests(), "way $way, arrives $arrives")
        }
    }

    @Test
    fun `a connection that broke is of no use and a new one works`() {
        val source = newDatabase()
        val desk = Watched(source, unsent = 1)
        val broken = desk.database.connection.also { it.autoCommit = false }
        val other = desk.database.connection
        val prepared = broken.prepareStatement("INSERT INTO requests (id) VALUES ('later')")
        broken.note("a")
        assertFailsWith<SQLException> { broken.commit() }

        for (use in listOf<() -> Unit>({ broken.rollback() }, { broken.commit() }, { broken.autoCommit = true }, { broken.note("b") }, { prepared.executeUpdate() })) {
            assertEquals("08003", assertFailsWith<SQLException> { use() }.sqlState)
        }
        assertTrue(broken.isClosed)
        assertFalse(broken.isValid(1))
        broken.close()
        assertFalse(desk.process.stopped)

        other.note("c")
        desk.database.connection.use { it.note("d") }
        assertEquals(listOf("c", "d"), source.requests())
    }

    @Test
    fun `a pool gets the connection that broke back and lends it to the next`() {
        val pool = Pool(newDatabase())
        val desk = Watched(pool, unsent = 1)
        assertFailsWith<SQLException> { desk.database.transaction { it.note("never committed") } }
        assertEquals(0, pool.lent)
        assertTrue(pool.only.autoCommit, "in the mode it was lent in")
        desk.database.transaction { it.note("next") }
        assertEquals(listOf("next"), pool.requests())
    }

    @Test
    fun `a closed connection of a running process is closed and no more`() {
        val connection = Watched(newDatabase()).database.connection.also { it.close() }
        assertEquals("08003", assertFailsWith<SQLException> { connection.note("a") }.sqlState)
        connection.close()
    }

    @Test
    fun `the commits of two connections are told apart and a stop rolls back what the other has open`() {
        val source = newDatabase()
        val desk = Watched(source, before = 4)
        val one = desk.database.connection.also { it.autoCommit = false }
        val two = desk.database.connection.also { it.autoCommit = false }
        one.note("one")
        assertEquals("booked", two.statusOf("b1"))
        two.commit()
        one.commit()
        two.note("two")
        two.commit()
        assertEquals(listOf(emptyList(), listOf("one"), listOf("two")), desk.commits)

        one.note("three")
        assertEquals("booked", two.statusOf("b1"))
        assertFailsWith<StoppedDatabase> { two.commit() }
        assertFailsWith<StoppedDatabase> { one.commit() }
        assertEquals(listOf("one", "two"), source.requests())
        source.connection.use { it.note("a new process") }
    }

    /** One connection that [close] gives back, as a pool does. */
    private class Pool(source: DataSource) : DataSource by source {
        val only: Connection = source.connection
        var lent = 0

        override fun getConnection(): Connection {
            lent++
            var closed = false
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                if (method.name == "close") {
                    if (!closed) lent--
                    closed = true
                    return@newProxyInstance null
                }
                try {
                    method.invoke(only, *args.orEmpty())
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            } as Connection
        }
    }

    @Test
    fun `a connection that a pool lends again does not hear the stopped process`() {
        val pool = Pool(newDatabase())
        val first = Watched(pool, before = 1)
        val old = first.database.connection.also { it.autoCommit = false }
        old.note("never committed")
        assertFailsWith<StoppedDatabase> { old.commit() }
        assertEquals(0, pool.lent, "the stop gives the connection back")
        assertTrue(pool.only.autoCommit, "in the mode it was lent in")

        val next = Watched(pool)
        next.database.transaction { connection ->
            connection.note("next")
            old.rollback()
            old.close()
            assertFailsWith<StoppedDatabase> { old.note("late") }
        }
        assertEquals(listOf(listOf("next")), next.commits)
        assertEquals(listOf("next"), pool.requests())
    }

    @Test
    fun `a statement names the watched connection and two of them are not equal`() {
        val database = Watched(newDatabase()).database
        database.connection.use { one ->
            one.createStatement().use { assertSame(one, it.connection) }
            database.connection.use { two -> assertEquals(2, setOf(one, two).size) }
        }
    }
}
