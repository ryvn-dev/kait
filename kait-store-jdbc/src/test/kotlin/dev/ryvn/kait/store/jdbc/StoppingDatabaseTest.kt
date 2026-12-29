@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.WriteScenario
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A service that runs nothing on Kait, stopped before and after each of its commits in SQLite and in PostgreSQL. */
abstract class StoppingDatabaseTest : TransactionStepFixture() {

    private suspend fun <A> verify(app: suspend CrashTest.Process.() -> A, replay: List<String> = emptyList(), scenario: WriteScenario<A>.() -> Unit) = verifyWrites(
        createStore = { clock ->
            execute("DELETE FROM $changesTable")
            InMemoryExecutionStore(clock = clock)
        },
        app = app,
        replay = replay,
        scenario = scenario,
    )

    private fun CrashTest.Process.own(): DataSource = stopping(newDataSource(), "SELECT run_id FROM $changesTable")

    /** Debits [run] one time: a repeat finds the row. */
    private fun debitOnce(connection: Connection, run: String): Long =
        if (rowsOf(connection, run) == 0) debit(connection, run) else rowsOf(connection, run).toLong()

    private fun rowsOf(connection: Connection, run: String): Int =
        connection.prepareStatement("SELECT count(*) FROM $changesTable WHERE run_id = ?").use { statement ->
            statement.setString(1, run)
            statement.executeQuery().use { row -> row.next(); row.getInt(1) }
        }

    @Test
    fun aServiceThatLooksFirstAnswersTheSameWhereverItStops() = runTest {
        verify({ own() }) {
            call("in a transaction") { own -> transaction(own) { debitOnce(it, "r1") } }
            call("in auto-commit mode") { own -> own.connection.use { debitOnce(it, "r2") } }
            invariant("each change is there one time") { assertEquals(1 to 1, changes("r1") to changes("r2")) }
        }
    }

    @Test
    fun aServiceThatOnlyAddsIsFoundWithTheRowTheCommitAndTheAnswer() = runTest {
        val found = assertFailsWith<AssertionError> {
            verify({ own() }) { call("debit") { own -> transaction(own) { debit(it, "r1") } } }
        }.message.orEmpty()
        assertContains(found, "stop-after@commit#1")
        assertContains(found, "The process stopped right after commit#1 (INSERT INTO $changesTable). A row with key \"r1\" was committed 2 times.")
        assertContains(found, "After that \"debit\" was told 2. Without a stop it is told 1.")
    }

    /** The stop at the commit of one transaction rolls back what the other has open, whichever comes first. */
    @Test
    fun twoOpenTransactionsStopAtTheCommitOfEither() = runTest {
        verify({ own() }, listOf("stop-before@commit#1", "stop-after@commit#1", "stop-before@commit#2", "stop-after@commit#2")) {
            call("both") { own ->
                own.connection.use { one ->
                    own.connection.use { two ->
                        one.autoCommit = false
                        two.autoCommit = false
                        rowsOf(two, "r2")
                        debitOnce(one, "r1")
                        if (interleavesWrites) debitOnce(two, "r2")
                        two.commit()
                        one.commit()
                    }
                }
                "done"
            }
            invariant("the change of the first is there one time") { assertEquals(1, changes("r1")) }
        }
    }

    /** SQLite has one writer at a time. */
    protected abstract val interleavesWrites: Boolean

    @Test
    fun aCommitThatTheDatabaseRefusesStaysRefused() = runTest {
        execute("CREATE UNIQUE INDEX ${changesTable}_once ON $changesTable (run_id)")
        verify({ own() }) {
            call("debit") { own ->
                try {
                    transaction(own) { debit(it, "r1") }
                } catch (_: SQLException) {
                    own.connection.use { rowsOf(it, "r1") }.toLong()
                }
            }
        }
    }
}

class SqliteStoppingDatabaseTest : StoppingDatabaseTest() {
    override val database = TransactionStepDatabase.Sqlite()
    override val interleavesWrites = false
}

class PostgresStoppingDatabaseTest : StoppingDatabaseTest() {
    override val database = TransactionStepDatabase.Postgres()
    override val interleavesWrites = true
}
