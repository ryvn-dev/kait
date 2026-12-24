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
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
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
            val shown = kept.createStatement().use { statement ->
                statement.executeQuery("SHOW transaction_isolation").use { row ->
                    row.next()
                    row.getString(1)
                }
            }
            assertEquals(isolation, shown)
        }
    }

    /** A data source that hands out [kept] every time and never closes it, as a pool hands a connection out again. */
    private class OneConnection(source: DataSource, kept: Connection) : DataSource by source {
        private val unclosed = object : Connection by kept {
            override fun close() = Unit
        }

        override fun getConnection(): Connection = unclosed

        override fun getConnection(username: String?, password: String?): Connection = unclosed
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
