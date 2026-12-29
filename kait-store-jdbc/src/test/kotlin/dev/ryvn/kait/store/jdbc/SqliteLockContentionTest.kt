@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Another connection holds the SQLite write lock: past the busy timeout of a store call, or while the tables are prepared. */
@Tag(ALSO_WITH_CODEC)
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
        assertEquals<Pair<Long?, Long?>>(version to version, conflict.expectedVersion to conflict.actualVersion)
        assertTrue("kept the database locked" in conflict.message!! && "Make the same change again" in conflict.message!!, conflict.message)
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

    @Test
    fun `a conversation save whose timeout is over while it waits for the lock or its commit leaves the old messages or the new`() = runTest {
        val store = JdbcConversationStore(source(), JdbcDialect.Sqlite).also { it.createSchema() }
        val old = VersionedConversation(listOf(Message.User("before")), 1)
        val new = VersionedConversation(listOf(Message.User("after")), 2)
        for (id in listOf("lock", "commit")) store.save(id, old.messages, VersionedConversation.NO_VERSION)

        val waiting = CountDownLatch(1)
        val blocked = WatchedDataSource(source()).apply {
            before = { _, sql -> if (sql.startsWith("INSERT INTO kait_conversations_hwm")) waiting.countDown() }
        }
        val atLock = whileAnotherWriterHoldsTheLock {
            timedOutSave(blocked.dataSource, "lock", new.messages) { assertTrue(waiting.await(30, TimeUnit.SECONDS)) }
        }
        atLock.await()
        val held = HeldStatement(source()) { it == WatchedDataSource.COMMIT }.also { it.arm() }
        val atCommit = timedOutSave(held.dataSource, "commit", new.messages, held::awaitReached)
        held.letGo()
        atCommit.await()

        for (id in listOf("lock", "commit")) {
            val stored = store.load(id)
            assertTrue(stored == old || stored == new, "$id: $stored")
            assertEquals(stored.version + 1, store.save(id, listOf(Message.User("next")), stored.version), id)
        }
    }

    /** A save of conversation [id] whose timeout ends once [reached] returned, which it does while the save is under way. */
    private fun TestScope.timedOutSave(source: DataSource, id: String, messages: List<Message>, reached: () -> Unit): Deferred<Unit> {
        var over = false
        val save = async {
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(1.minutes) {
                    launch { try { awaitCancellation() } finally { over = true } }
                    JdbcConversationStore(source, JdbcDialect.Sqlite).save(id, messages, 1)
                }
            }
            Unit
        }
        runCurrent()
        reached()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertTrue(over && !save.isCompleted, "the timeout did not end while the save was under way")
        return save
    }

    @Test
    fun `createSchema and migrateSchema on tables that exist wait for another writer`() {
        val runs = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        val conversations = JdbcConversationStore(source(), JdbcDialect.Sqlite)
        runBlocking { runs.createSchema(); conversations.createSchema() }

        val failures = failuresBesideAWriter(
            "createSchema of the execution store" to runs::createSchema,
            "migrateSchema of the execution store" to runs::migrateSchema,
            "createSchema of the conversation store" to conversations::createSchema,
            "migrateSchema of the conversation store" to conversations::migrateSchema,
        )

        assertEquals(emptyMap(), failures)
    }

    @Test
    fun `a first createSchema and a migration wait for another writer`() {
        execute(
            "CREATE TABLE old (conversation_id TEXT NOT NULL PRIMARY KEY, version INTEGER NOT NULL, payload TEXT NOT NULL, updated_at TEXT NOT NULL)",
            "CREATE TABLE old_schema (name TEXT NOT NULL PRIMARY KEY, version INTEGER NOT NULL)",
            "INSERT INTO old_schema VALUES ('conversation', 1)",
        )
        val runs = JdbcExecutionStore(source(), JdbcDialect.Sqlite)
        val conversations = JdbcConversationStore(source(), JdbcDialect.Sqlite)
        val old = JdbcConversationStore(source(), JdbcDialect.Sqlite, tableName = "old")

        val failures = failuresBesideAWriter(
            "createSchema of the execution store" to runs::createSchema,
            "createSchema of the conversation store" to conversations::createSchema,
            "migrateSchema of version 1 conversation tables" to old::migrateSchema,
        )

        assertEquals(emptyMap(), failures)
        runBlocking { runs.createSchema(); conversations.createSchema(); old.createSchema() }
    }

    @Test
    fun `createSchema blocked past the busy timeout on every try throws the driver's exception and creates nothing`() {
        whileAnotherWriterHoldsTheLock {
            for (create in listOf(
                JdbcExecutionStore(source(busyTimeoutMillis = 50), JdbcDialect.Sqlite)::createSchema,
                JdbcConversationStore(source(busyTimeoutMillis = 50), JdbcDialect.Sqlite)::createSchema,
            )) {
                val failure = assertFailsWith<SQLiteException> { runBlocking { create() } }
                assertEquals(SQLiteErrorCode.SQLITE_BUSY, failure.resultCode)
            }
        }

        val tables = source().connection.use { connection ->
            connection.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_master").use { row -> row.next(); row.getInt(1) } }
        }
        assertEquals(0, tables)
    }

    @Test
    fun `stores that create the same new tables at once all succeed`(): Unit = runBlocking {
        val calls = List(8) {
            listOf(JdbcExecutionStore(source(), JdbcDialect.Sqlite)::createSchema, JdbcConversationStore(source(), JdbcDialect.Sqlite)::createSchema)
        }.flatten()

        calls.map { create -> async { create() } }.awaitAll()
    }

    /** What each of [calls] threw, all started while another connection holds the write lock for 1.5 s: longer than all waits between tries. */
    private fun failuresBesideAWriter(vararg calls: Pair<String, suspend () -> Unit>): Map<String, Throwable> =
        source().connection.use { other ->
            other.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            val release = thread { Thread.sleep(1_500); other.createStatement().use { it.execute("ROLLBACK") } }
            try {
                runBlocking { calls.map { (name, call) -> async { name to runCatching { call() }.exceptionOrNull() } }.awaitAll() }
                    .mapNotNull { (name, failure) -> failure?.let { name to it } }.toMap()
            } finally {
                release.join()
            }
        }

    private fun execute(vararg statements: String) = source().connection.use { connection ->
        connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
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
