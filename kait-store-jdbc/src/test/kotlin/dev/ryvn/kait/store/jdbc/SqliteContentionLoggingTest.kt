@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.event.Level
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A store transaction the database aborts because another writer holds the lock is logged, once per abort. */
class SqliteContentionLoggingTest {
    private val directory: File = Files.createTempDirectory("kait-sqlite-contention-log").toFile()
    private val databaseUrl = "jdbc:sqlite:${File(directory, "locked.db").path}"

    @BeforeEach
    fun clear() = CapturedLogs.clear()

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `every contention abort is logged at WARN with its attempt, and giving up once more with the cause`(): Unit = runBlocking {
        val store = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        store.createSchema()
        val version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("state-secret"), RunSnapshot.NO_VERSION)
        val impatient = JdbcExecutionStore(source(busyTimeoutMillis = 50), JdbcDialect.Sqlite)
        CapturedLogs.clear()

        whileAnotherWriterHoldsTheLock {
            assertFailsWith<ExecutionConflictException> {
                runBlocking { impatient.saveRun("r1", RunStatus.Running, JsonPrimitive("state-secret"), version) }
            }
        }

        val lines = CapturedLogs.from("dev.ryvn.kait.store.jdbc")
        assertTrue(lines.all { it.level == Level.WARN }, lines.toString())
        assertEquals(listOf(1, 2, 3), lines.map { it.keyValues["attempt"] }, lines.toString())
        assertTrue(lines.all { it.throwable is SQLException }, lines.toString())
        assertEquals(listOf(false, false, true), lines.map { it.keyValues["exhausted"] }, lines.toString())
        for (line in lines) assertFalse("state-secret" in line.message + line.keyValues, line.toString())
    }

    @Test
    fun `a transaction that commits logs nothing`(): Unit = runBlocking {
        val store = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        store.createSchema()
        store.saveRun("r1", RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION)

        assertEquals(emptyList(), CapturedLogs.from("dev.ryvn.kait.store.jdbc"))
    }

    private fun source(busyTimeoutMillis: Int = 3_000): SQLiteDataSource =
        SQLiteDataSource().apply {
            url = databaseUrl
            setBusyTimeout(busyTimeoutMillis)
        }

    private fun <T> whileAnotherWriterHoldsTheLock(block: () -> T): T =
        source().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("BEGIN IMMEDIATE")
                try {
                    block()
                } finally {
                    statement.execute("ROLLBACK")
                }
            }
        }
}
