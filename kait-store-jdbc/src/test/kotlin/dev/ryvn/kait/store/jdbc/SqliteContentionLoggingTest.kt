@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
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
@Tag(ALSO_WITH_CODEC)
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
        assertEquals(listOf(1, 2, 3, 4, 5), lines.map { it.keyValues["attempt"] }, lines.toString())
        assertTrue(lines.all { it.throwable is SQLException }, lines.toString())
        assertEquals(listOf(false, false, false, false, true), lines.map { it.keyValues["exhausted"] }, lines.toString())
        val waits = lines.map { it.keyValues["delayMillis"] as Long? }
        assertEquals(null, waits.last(), lines.toString())
        for ((wait, window) in waits.dropLast(1).zip(listOf(50L, 100L, 200L, 400L))) {
            assertTrue(wait!! in window / 2..window, "waited $wait ms in a window of $window ms")
        }
        for (line in lines) assertFalse("state-secret" in line.message + line.keyValues, line.toString())
    }

    @Test
    fun `a cancellation ends the wait between two tries and nothing is written`(): Unit = runBlocking {
        val store = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        store.createSchema()
        val version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("before"), RunSnapshot.NO_VERSION)
        val clock = TestScope()
        val waiting = JdbcExecutionStore(
            source(busyTimeoutMillis = 0), JdbcDialect.Sqlite, dispatcher = StandardTestDispatcher(clock.testScheduler),
        )
        CapturedLogs.clear()

        whileAnotherWriterHoldsTheLock {
            val save = clock.async { waiting.saveRun("r1", RunStatus.Running, JsonPrimitive("after"), version) }
            clock.runCurrent()
            assertTrue(save.isActive)
            save.cancel()
            clock.runCurrent()
            assertTrue(save.isCancelled)
        }

        assertEquals(1, CapturedLogs.from("dev.ryvn.kait.store.jdbc").size)
        assertEquals(JsonPrimitive("before"), store.loadRun("r1")!!.run.state)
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
