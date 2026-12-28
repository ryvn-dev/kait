@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.deleteUnnamedFiles
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What deleteFinishedRuns does to the files of the runs it deletes, when the file tables are in its database. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcFilesOfDeletedRunsTest {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val empty = JsonObject(emptyMap())
    private val mebibyte = 1024 * 1024

    @BeforeEach
    fun prepare() {
        prepareStorage()
    }

    @AfterEach
    fun dispose() {
        disposeStorage()
    }

    private fun files(source: DataSource = newDataSource()) = JdbcFileStore(source, dialect, tablePrefix)

    private fun executions(source: DataSource = newDataSource()) = JdbcExecutionStore(source, dialect, tablePrefix)

    private fun bytesOf(seed: Int, size: Int): ByteArray = ByteArray(size).also { java.util.Random(seed.toLong()).nextBytes(it) }

    private suspend fun FileStore.put(runId: String, bytes: ByteArray): FileContentPart {
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return FileContentPart(id, bytes.size.toLong(), "application/octet-stream").also { save(runId, it) { ByteArrayInputStream(bytes) } }
    }

    private suspend fun FileStore.read(runId: String, id: String): ByteArray? = open(runId, id)?.let { withContext(Dispatchers.IO) { it.use { stream -> stream.readBytes() } } }

    private fun count(sql: String): Int = newDataSource().connection.use { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(sql).use { row -> row.next(); row.getInt(1) } }
    }

    private fun exists(table: String): Boolean = runCatching { count("SELECT COUNT(*) FROM $tablePrefix$table") }.isSuccess

    private suspend fun finishedRun(store: JdbcExecutionStore, runId: String, status: RunStatus = RunStatus.Finished) {
        store.saveRun(runId, status, empty, RunSnapshot.NO_VERSION)
    }

    @Test
    fun `deleteFinishedRuns removes the files of the runs it deletes and of no other run`() = runBlocking<Unit> {
        val execution = executions().also { it.createSchema(); it.migrateSchema() }
        finishedRun(execution, "old-1")
        finishedRun(execution, "old-2")
        finishedRun(execution, "alive", RunStatus.Running)
        val store = files()
        val gone = listOf("old-1" to store.put("old-1", bytesOf(8, 2 * mebibyte)), "old-1" to store.put("old-1", bytesOf(9, 10)), "old-2" to store.put("old-2", bytesOf(10, 10)))
        val kept = listOf("alive" to store.put("alive", bytesOf(8, 2 * mebibyte)), "never-a-run" to store.put("never-a-run", bytesOf(9, 10)))

        assertEquals(2, execution.deleteFinishedRuns(Instant.now().plusSeconds(3600), limit = 10))

        gone.forEach { (runId, part) -> assertNull(store.open(runId, part.id), "the file of deleted run $runId") }
        kept.forEach { (runId, part) -> assertNotNull(store.open(runId, part.id), "the file of $runId") }
        assertEquals(0, count("SELECT COUNT(*) FROM ${tablePrefix}file_chunks WHERE run_id IN ('old-1', 'old-2')"))
        assertEquals(2, count("SELECT COUNT(*) FROM ${tablePrefix}files"))
    }

    @Test
    fun `deleteFinishedRuns stopped between a run's rows and its file rows deletes neither`() = runBlocking<Unit> {
        executions().also { it.createSchema(); it.migrateSchema() }
        finishedRun(executions(), "old-1")
        val part = files().put("old-1", bytesOf(11, mebibyte + 1))
        val watched = WatchedDataSource(newDataSource())
        val runRowDeleted = AtomicInteger()
        watched.after = { _, sql -> if (sql.startsWith("DELETE FROM ${tablePrefix}runs")) runRowDeleted.incrementAndGet() }
        watched.before = { connection, sql ->
            if (sql.startsWith("DELETE FROM ${tablePrefix}file")) {
                assertEquals(1, runRowDeleted.get(), "the run's row is deleted before its file rows")
                runCatching { connection.close() }
                throw SQLException("the process stopped between the two statements", "08006")
            }
        }

        assertFailsWith<SQLException> { executions(watched.dataSource).deleteFinishedRuns(Instant.now().plusSeconds(3600), limit = 10) }

        assertNotNull(executions().loadRun("old-1"), "the run is still there")
        assertContentEquals(bytesOf(11, mebibyte + 1), files().read("old-1", part.id))
        assertEquals(1, executions().deleteFinishedRuns(Instant.now().plusSeconds(3600), limit = 10))
        assertNull(executions().loadRun("old-1"))
        assertNull(files().open("old-1", part.id))
    }

    @Test
    fun `file - stopped between deleteFinishedRuns and deleteUnnamedFiles - the next clean-up removes the files of the run that is gone`() = runBlocking<Unit> {
        val execution = executions().also { it.createSchema(); it.migrateSchema() }
        finishedRun(execution, "old-1")
        finishedRun(execution, "alive", RunStatus.Running)
        val outside = InMemoryFileStore()
        val gone = outside.put("old-1", bytesOf(12, mebibyte + 1))
        val kept = outside.put("alive", bytesOf(12, mebibyte + 1))

        assertEquals(1, execution.deleteFinishedRuns(Instant.now().plusSeconds(3600), limit = 10))
        assertNotNull(outside.open("old-1", gone.id), "the stop: the run is gone and its file outside the database is still there")

        assertEquals(1, deleteUnnamedFiles(executions(), outside, Instant.now().plusSeconds(3600)))
        assertNull(outside.open("old-1", gone.id))
        assertContentEquals(bytesOf(12, mebibyte + 1), outside.read("alive", kept.id))
        assertEquals(0, deleteUnnamedFiles(executions(), outside, Instant.now().plusSeconds(3600)))
    }

    @Test
    fun `deleteFinishedRuns without file tables in its database deletes runs as before`() = runBlocking<Unit> {
        val execution = executions().also { it.createSchema() }
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement -> listOf("file_chunks", "files").forEach { statement.execute("DROP TABLE $tablePrefix$it") } }
        }
        finishedRun(execution, "old-1")

        assertEquals(1, execution.deleteFinishedRuns(Instant.now().plusSeconds(3600), limit = 10))
        assertTrue(!exists("files"))
    }
}

class SqliteFilesOfDeletedRunsTest : JdbcFilesOfDeletedRunsTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-deleted-files").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "files.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresFilesOfDeletedRunsTest : JdbcFilesOfDeletedRunsTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_h") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL tests of files of deleted runs")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTablesOf(tablePrefix)
    }
}
