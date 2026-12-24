@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.util.UUID
import javax.sql.DataSource

/** `readChildren` over a database: every handle is a store of its own over a new data source, as another process has. */
abstract class JdbcReadChildrenCases : ReadChildrenCases() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    override fun openStore(): ExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix = tablePrefix)

    override fun openStore(dispatcher: CoroutineDispatcher): ExecutionStore =
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix = tablePrefix, dispatcher = dispatcher)

    override fun prepareStorage(): Unit = runBlocking {
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix = tablePrefix).createSchema()
    }
}

class SqliteReadChildrenTest : JdbcReadChildrenCases() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-read-children").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

/** Runs against the PostgreSQL database named by KAIT_TEST_POSTGRES_URL, and is skipped without it. */
class PostgresReadChildrenTest : JdbcReadChildrenCases() {
    private val databaseUrl: String? = System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = "kait_rc" + UUID.randomUUID().toString().replace("-", "").take(12) + "_"

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun prepareStorage() {
        assumeTrue(databaseUrl != null, "KAIT_TEST_POSTGRES_URL is not set, so the PostgreSQL readChildren tests were not run.")
        super.prepareStorage()
    }

    override fun disposeStorage() {
        if (databaseUrl == null) return
        // Every table with this test's prefix, read from the catalog: a list here once missed the tables a later format added.
        newDataSource().connection.use { connection ->
            val tables = connection.prepareStatement(
                "SELECT quote_ident(tablename) FROM pg_tables WHERE schemaname = current_schema() AND left(tablename, ?) = ?",
            ).use { statement ->
                statement.setInt(1, tablePrefix.length)
                statement.setString(2, tablePrefix)
                statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
            }
            connection.createStatement().use { statement -> tables.forEach { statement.execute("DROP TABLE IF EXISTS $it") } }
        }
    }
}
