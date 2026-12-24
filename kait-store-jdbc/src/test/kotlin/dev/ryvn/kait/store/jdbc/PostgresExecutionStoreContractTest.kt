@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.released.Database
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The execution store contract on PostgreSQL with every session at [isolation]. */
abstract class PostgresExecutionStoreContract(private val isolation: String) : JdbcExecutionStoreContract() {

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_x") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL execution store contract at $isolation")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource(isolation)

    override fun disposeStore() {
        PostgresTestDatabase.dropTables(*Database.storeTables.map { tablePrefix + it }.toTypedArray())
    }

    @Test
    fun `every connection of this contract runs at the isolation level under test`() {
        assertEquals(isolation, PostgresTestDatabase.sessionIsolation(newDataSource()))
    }

    @Test
    fun `an amount added to a total another transaction is changing waits for it and is not tried again`(): Unit = runBlocking {
        val totals = tablePrefix + "limit_totals"
        val first = openSameStorage(Clock.systemUTC())
        assertEquals(LimitTotal(1, 0), first.addToLimitTotal("tokens", 1))
        val tries = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql.startsWith("INSERT INTO $totals")) tries.incrementAndGet() }
        val second = JdbcExecutionStore(watched.dataSource, dialect, tablePrefix, Clock.systemUTC())

        val added = newDataSource().connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.executeUpdate("UPDATE $totals SET used = used + 10 WHERE limit_key = 'tokens'") }
            val waiting = async(Dispatchers.IO) { second.addToLimitTotal("tokens", 5) }
            val start = TimeSource.Monotonic.markNow()
            while (waitingForARowOf(totals) == 0) {
                check(start.elapsedNow() < 30.seconds) { "No session waited for a row of $totals within 30 s." }
                delay(20)
            }
            other.commit()
            waiting.await()
        }

        assertEquals(LimitTotal(16, 0), added)
        assertEquals(1, tries.get(), "The transaction was run again, so the database aborted it at $isolation.")
    }

    @Test
    fun `an amount added to a total leaves a connection that is used again at the level it had`(): Unit = runBlocking {
        openSameStorage(Clock.systemUTC()).addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val store = JdbcExecutionStore(OneConnection(newDataSource(), kept), dialect, tablePrefix, Clock.systemUTC())
            val level = kept.transactionIsolation

            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))

            assertEquals(level, kept.transactionIsolation)
            assertEquals(isolation, shownLevel(kept))
        }
    }

    @Test
    fun `a transaction that fails leaves a connection that is used again at the level and commit mode it had`(): Unit = runBlocking {
        openSameStorage(Clock.systemUTC()).addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val failing = AtomicBoolean(false)
            // The database itself refuses a statement, so the transaction is one that only a rollback ends.
            val source = OneConnection(
                newDataSource(),
                kept,
                beforeStatement = { if (failing.get()) kept.createStatement().use { it.execute("SELECT 1/0") } },
            )
            val store = JdbcExecutionStore(source, dialect, tablePrefix, Clock.systemUTC())
            assertEquals(LimitTotal(1, 0), store.limitTotal("tokens"))
            val level = kept.transactionIsolation
            failing.set(true)

            // At every level a session can have one of the two moves it: the read raises it, the addition lowers it.
            assertFailsWith<SQLException> { store.limitTotal("tokens") }
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit, "after a read that failed")
            assertEquals(isolation, shownLevel(kept))
            assertFailsWith<SQLException> { store.addToLimitTotal("tokens", 5) }
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit, "after an addition that failed")
            assertEquals(isolation, shownLevel(kept))

            failing.set(false)
            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit)
        }
    }

    @Test
    fun `a rollback that fails leaves the transaction open, so that half a change is not stored`(): Unit = runBlocking {
        val other = openSameStorage(Clock.systemUTC())
        other.addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val failing = AtomicBoolean(false)
            // The addition has changed the row when its last statement, the read of the total, fails.
            val source = OneConnection(
                newDataSource(),
                kept,
                beforeStatement = { sql -> if (failing.get() && sql.startsWith("SELECT")) throw SQLException("the statement failed") },
                beforeRollback = { if (failing.get()) throw SQLException("the rollback failed") },
            )
            val store = JdbcExecutionStore(source, dialect, tablePrefix, Clock.systemUTC())
            assertEquals(LimitTotal(1, 0), store.limitTotal("tokens"))
            val level = kept.transactionIsolation
            failing.set(true)

            val failure = assertFailsWith<SQLException> { store.addToLimitTotal("tokens", 5) }

            assertEquals("the statement failed", failure.message)
            assertEquals(listOf("the rollback failed"), failure.suppressed.map { it.message })
            assertFalse(kept.autoCommit, "Auto-commit was turned on while the transaction was open, which commits it.")
            assertEquals(LimitTotal(1, 0), other.limitTotal("tokens"))

            // What the owner of the connection does next, a pool when the connection is closed: roll back and reset.
            failing.set(false)
            kept.rollback()
            kept.autoCommit = true
            kept.transactionIsolation = level
            assertEquals(LimitTotal(1, 0), other.limitTotal("tokens"))
            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))
            assertEquals(isolation, shownLevel(kept))
        }
    }

    /**
     * A data source that hands out [kept] every time and never closes it, as a pool hands a connection out again.
     * [beforeStatement] is called with the text of each statement before it is prepared, and [beforeRollback] before
     * each rollback; what either throws is what the store sees.
     */
    private class OneConnection(
        source: DataSource,
        kept: Connection,
        beforeStatement: (String) -> Unit = {},
        beforeRollback: () -> Unit = {},
    ) : DataSource by source {
        private val unclosed = object : Connection by kept {
            override fun close() = Unit

            override fun prepareStatement(sql: String): PreparedStatement {
                beforeStatement(sql)
                return kept.prepareStatement(sql)
            }

            override fun rollback() {
                beforeRollback()
                kept.rollback()
            }
        }

        override fun getConnection(): Connection = unclosed

        override fun getConnection(username: String?, password: String?): Connection = unclosed
    }

    private fun shownLevel(connection: Connection): String =
        connection.createStatement().use { statement ->
            statement.executeQuery("SHOW transaction_isolation").use { row ->
                row.next()
                row.getString(1)
            }
        }

    private fun waitingForARowOf(table: String): Int =
        PostgresTestDatabase.dataSource().connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND position(? in query) > 0",
            ).use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { row ->
                    row.next()
                    row.getInt(1)
                }
            }
        }
}

class PostgresExecutionStoreContractTest : PostgresExecutionStoreContract("read committed")

class PostgresRepeatableReadExecutionStoreContractTest : PostgresExecutionStoreContract("repeatable read")

class PostgresSerializableExecutionStoreContractTest : PostgresExecutionStoreContract("serializable")
