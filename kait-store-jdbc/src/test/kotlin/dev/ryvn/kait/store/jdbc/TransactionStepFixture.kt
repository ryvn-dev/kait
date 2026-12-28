@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** One database that holds the tables of an application and of its execution store. */
sealed class TransactionStepDatabase(internal val dialect: JdbcDialect) {
    abstract val prefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    abstract fun dataSource(): DataSource

    /** Another database than that of [dataSource]. */
    abstract fun otherDataSource(): DataSource

    abstract fun prepare()

    abstract fun dispose()

    class Sqlite : TransactionStepDatabase(JdbcDialect.Sqlite) {
        private lateinit var directory: File

        override val prefix: String = "kait_"

        override fun dataSource(): DataSource = file("app.db")

        override fun otherDataSource(): DataSource = file("other.db")

        private fun file(name: String) = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, name).path}" }

        override fun prepare() {
            directory = Files.createTempDirectory("kait-transaction-step").toFile()
        }

        override fun dispose() {
            directory.deleteRecursively()
        }
    }

    class Postgres : TransactionStepDatabase(JdbcDialect.PostgreSql) {
        override val prefix: String = PostgresTestDatabase.uniqueName("kait_ts") + "_"

        private val otherSchema = prefix + "elsewhere"

        override fun dataSource(): DataSource = PostgresTestDatabase.dataSource()

        /** A schema of its own, since a test has one PostgreSQL database: it has other tables, or none, under the same names. */
        override fun otherDataSource(): DataSource =
            PostgresTestDatabase.dataSource().also { (it as org.postgresql.ds.PGSimpleDataSource).currentSchema = otherSchema }

        override fun prepare() {
            PostgresTestDatabase.assumeAvailable("a step in the caller's transaction")
            PostgresTestDatabase.execute("CREATE SCHEMA IF NOT EXISTS $otherSchema")
        }

        override fun dispose() {
            PostgresTestDatabase.dropTablesOf(prefix)
            PostgresTestDatabase.execute("DROP SCHEMA IF EXISTS $otherSchema CASCADE")
        }
    }
}

/** An application whose change is a row of its own table, made with a transaction step in either form. */
abstract class TransactionStepFixture {
    protected abstract val database: TransactionStepDatabase

    /** Who opens and commits the transaction. */
    enum class Form { KaitCommits, CallerCommits }

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        database.prepare()
        store().createSchema()
        execute("CREATE TABLE $changesTable (run_id TEXT NOT NULL, cents INTEGER NOT NULL)")
    }

    @AfterEach
    fun dropTables() = database.dispose()

    /** [test] once for each form, each time on empty tables. */
    protected fun eachForm(test: suspend CoroutineScope.(Form) -> Unit): List<DynamicTest> = Form.entries.map { form ->
        DynamicTest.dynamicTest("$form") {
            dropTables()
            createTables()
            runBlocking { test(form) }
        }
    }

    protected val changesTable: String get() = "${database.prefix}app_changes"

    protected fun newDataSource(): DataSource = database.dataSource()

    protected fun store(source: DataSource = newDataSource()): JdbcExecutionStore = JdbcExecutionStore(source, database.dialect, database.prefix)

    /** The application's change: one row for [run]. Returns how many it has now. */
    protected fun debit(connection: Connection, run: String): Long {
        connection.prepareStatement("INSERT INTO $changesTable (run_id, cents) VALUES (?, 1)").use {
            it.setString(1, run)
            it.executeUpdate()
        }
        return count(connection, run)
    }

    private fun count(connection: Connection, run: String): Long =
        connection.prepareStatement("SELECT count(*) FROM $changesTable WHERE run_id = ?").use { statement ->
            statement.setString(1, run)
            statement.executeQuery().use { row ->
                row.next()
                row.getLong(1)
            }
        }

    /** The committed rows of [run]. */
    protected fun changes(run: String): Int = newDataSource().connection.use { count(it, run).toInt() }

    protected fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    /** Runs [block] in a transaction of the application, as `@Transactional` does: committed when it returns, else rolled back. */
    protected fun <T> transaction(source: DataSource = newDataSource(), block: (Connection) -> T): T =
        source.connection.use { connection ->
            connection.autoCommit = false
            val result = try {
                block(connection)
            } catch (failure: Throwable) {
                connection.rollback()
                throw failure
            }
            connection.commit()
            result
        }

    /** The step of [run] in this form, its transaction opened on [source] by whoever commits it. */
    protected suspend fun Form.step(
        run: String,
        source: DataSource = newDataSource(),
        cents: Int = 1,
        block: (Connection) -> Long = { connection -> debit(connection, run) },
    ): WriteOutcome<Long> = when (this) {
        Form.KaitCommits -> store(source).transactionStep(run, "debit", "$cents cents", block)
        Form.CallerCommits -> transaction(source) { store().transactionStepIn(it, run, "debit", "$cents cents", block) }
    }

    protected fun <T> assertDone(outcome: WriteOutcome<T>, repeated: Boolean): T {
        val done = assertIs<WriteOutcome.Done<T>>(outcome, "$outcome")
        assertEquals(repeated, done.repeated, "$outcome")
        return done.value
    }
}
