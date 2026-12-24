@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JdbcExecutionStoreSchemaTest {
    private val directory: File = Files.createTempDirectory("kait-sqlite-execution-schema").toFile()
    private val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `schema creation is idempotent and a schema-qualified prefix keeps its own tables`() = runTest {
        val qualified = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, tablePrefix = "main.durable_")
        val plain = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
        qualified.createSchema()
        qualified.createSchema()
        plain.createSchema()

        val version = qualified.saveRun("r1", RunStatus.Running, JsonPrimitive("q"), RunSnapshot.NO_VERSION)
        qualified.startStep("r1", StepKey("book", 1), JsonPrimitive("intent"), version)

        assertEquals(listOf(StepKey("book", 1)), qualified.loadRun("r1")!!.outcomeUnknown.map { it.step })
        assertEquals(null, plain.loadRun("r1"))
        assertEquals(
            listOf(
                "durable_approvals", "durable_file_chunks", "durable_files", "durable_limit_totals", "durable_run_configs", "durable_run_leases", "durable_run_record_aliases", "durable_run_record_events",
                "durable_run_record_heads", "durable_runs", "durable_schema", "durable_steps",
                "kait_approvals", "kait_file_chunks", "kait_files", "kait_limit_totals", "kait_run_configs", "kait_run_leases", "kait_run_record_aliases", "kait_run_record_events",
                "kait_run_record_heads", "kait_runs", "kait_schema", "kait_steps",
            ),
            tables(),
        )
    }

    @Test
    fun `table prefix that is not a plain identifier is rejected`() {
        listOf("kait; DROP TABLE users; --", "", "a.b.c_", "1kait_").forEach { prefix ->
            val failure = assertFailsWith<IllegalArgumentException> { JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, prefix) }
            assertTrue(failure.message!!.contains("plain SQL identifier prefix"), failure.message)
        }
    }

    @Test
    fun `postgres schema qualifies tables and keeps the index name unqualified`() {
        val schema = JdbcExecutionStore(dataSource, JdbcDialect.PostgreSql, tablePrefix = "app.kait_").schema

        assertEquals("CREATE INDEX IF NOT EXISTS kait_runs_unfinished ON app.kait_runs (run_id) WHERE status IN ('running', 'waiting')", schema[10])
        assertTrue(schema[4].startsWith("CREATE TABLE IF NOT EXISTS app.kait_run_leases ("), schema[4])
        assertTrue(schema[5].startsWith("CREATE TABLE IF NOT EXISTS app.kait_run_record_heads ("), schema[5])
        assertTrue(schema[6].startsWith("CREATE TABLE IF NOT EXISTS app.kait_run_record_events ("), schema[6])
        assertTrue(schema[7].startsWith("CREATE TABLE IF NOT EXISTS app.kait_run_record_aliases ("), schema[7])
        assertTrue(schema[8].startsWith("CREATE TABLE IF NOT EXISTS app.kait_run_configs ("), schema[8])
        assertTrue(schema[9].startsWith("CREATE TABLE IF NOT EXISTS app.kait_limit_totals ("), schema[9])
        assertTrue(schema[6].contains("seq BIGINT NOT NULL"), schema[6])
        assertTrue(schema[0].startsWith("CREATE TABLE IF NOT EXISTS app.kait_runs ("), schema[0])
        assertTrue(schema[0].contains("version BIGINT NOT NULL"), schema[0])
        assertTrue(schema[1].contains("run_version BIGINT NOT NULL"), schema[1])
        assertTrue(schema[3].startsWith("CREATE TABLE IF NOT EXISTS app.kait_schema ("), schema[3])
    }

    @Test
    fun `a page of runs to resume is read from the index of unfinished runs and never sorts`() = runTest {
        val store = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()

        listOf(store.listFirstSql, store.listAfterSql).forEach { sql ->
            val plan = dataSource.connection.use { connection ->
                connection.prepareStatement("EXPLAIN QUERY PLAN $sql").use { statement ->
                    statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString("detail")) } }
                }
            }
            assertTrue(plan.single().contains("USING INDEX kait_runs_unfinished"), plan.toString())
        }
    }

    private fun tables(): List<String> =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }
        }
}
