@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/** `turnStep` over a database: every handle is a store of its own over a new data source, as another process has. */
abstract class JdbcTurnStepCases : TurnStepCases() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    override fun openStore(): ExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock)

    override fun prepareStorage(): Unit = runBlocking {
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix = tablePrefix).createSchema()
    }

    @Test
    fun `turn step - deleteFinishedRuns leaves a finished turn while the row that needs it has no end`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.RunFinish) }
        assertFailsWith<ProcessStopped> { first.enter() }
        val later = Instant.now().plusSeconds(3_600)

        assertEquals(0, (openStore() as JdbcExecutionStore).deleteFinishedRuns(later, 10))

        assertNull(Process().enter(listOf("Charge order 7")), "the answer is still there to be recorded")
        assertIs<StepRecord.Completed>(row(0))
    }
}

class SqliteTurnStepTest : JdbcTurnStepCases() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-turn-step").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

/** Runs against the PostgreSQL database named by KAIT_TEST_POSTGRES_URL, and is skipped without it. */
class PostgresTurnStepTest : JdbcTurnStepCases() {
    private val databaseUrl: String? = System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = "kait_ts" + UUID.randomUUID().toString().replace("-", "").take(12) + "_"

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun prepareStorage() {
        assumeTrue(databaseUrl != null, "KAIT_TEST_POSTGRES_URL is not set, so the PostgreSQL turnStep tests were not run.")
        super.prepareStorage()
    }

    override fun disposeStorage() {
        if (databaseUrl == null) return
        val tables = listOf("runs", "steps", "approvals", "schema", "run_leases", "run_record_heads", "run_record_events", "run_record_aliases")
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement -> tables.forEach { statement.execute("DROP TABLE IF EXISTS $tablePrefix$it") } }
        }
    }
}
