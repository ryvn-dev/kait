@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Another connection holds the SQLite write lock longer than the store's busy timeout. */
class SqliteLockContentionTest {
    private val directory: File = Files.createTempDirectory("kait-sqlite-lock").toFile()
    private val databaseUrl = "jdbc:sqlite:${File(directory, "locked.db").path}"

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `a run change blocked by another writer past the busy timeout gets a stale version conflict and writes nothing`(): Unit = runBlocking {
        val store = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        store.createSchema()
        val version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("before"), RunSnapshot.NO_VERSION)
        val impatient = JdbcExecutionStore(source(busyTimeoutMillis = 50), JdbcDialect.Sqlite)

        val conflict = whileAnotherWriterHoldsTheLock {
            assertFailsWith<ExecutionConflictException> {
                runBlocking { impatient.saveRun("r1", RunStatus.Running, JsonPrimitive("after"), version) }
            }
        }

        assertEquals("KAIT-E126", conflict.code)
        assertEquals(ExecutionConflictReason.StaleVersion, conflict.reason)
        assertEquals(version, conflict.expectedVersion)
        assertEquals(JsonPrimitive("before"), store.loadRun("r1")!!.run.state)
        assertEquals(version + 1, impatient.saveRun("r1", RunStatus.Running, JsonPrimitive("after"), version))
    }

    @Test
    fun `a conversation save blocked by another writer past the busy timeout gets a version conflict and writes nothing`(): Unit = runBlocking {
        val store = JdbcConversationStore(source(), JdbcDialect.Sqlite)
        store.createSchema()
        val version = store.save("c1", listOf(Message.User("before")), VersionedConversation.NO_VERSION)
        val impatient = JdbcConversationStore(source(busyTimeoutMillis = 50), JdbcDialect.Sqlite)

        val conflict = whileAnotherWriterHoldsTheLock {
            assertFailsWith<ConversationVersionConflictException> {
                runBlocking { impatient.save("c1", listOf(Message.User("after")), version) }
            }
        }

        assertEquals("KAIT-E124", conflict.code)
        assertEquals(version, conflict.expectedVersion)
        assertEquals(VersionedConversation(listOf(Message.User("before")), version), store.load("c1"))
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
