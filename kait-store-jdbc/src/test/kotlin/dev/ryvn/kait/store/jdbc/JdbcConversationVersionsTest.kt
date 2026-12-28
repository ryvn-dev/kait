@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Usage
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.VersionedConversation.Companion.NO_VERSION
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Conversation versions are never handed out twice for one conversation id, also after its row is deleted with SQL:
 * the high-water table `<tableName>_hwm` keeps the last version, and a save takes and raises it in its own transaction.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcConversationVersionsTest {

    protected abstract val dialect: JdbcDialect

    /** Schema-qualified conversation table. */
    protected abstract val tableName: String

    /** A new data source over the same database on every call, as another process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val highWaterTable: String get() = "${tableName}_hwm"

    private val markerTable: String get() = "${tableName}_schema"

    @BeforeEach
    fun open() {
        prepareStorage()
    }

    @AfterEach
    fun close() {
        disposeStorage()
    }

    @Test
    fun `a conversation deleted with SQL and created again continues its versions, so both stale versions conflict`(): Unit = runBlocking {
        val writer = created()
        val other = store()
        val first = writer.save("desk", listOf(Message.User("one")), NO_VERSION)
        val second = writer.save("desk", listOf(Message.User("one"), Message.User("two")), first)
        delete("desk")
        val gap = other.load("desk")
        val recreated = other.save("desk", listOf(Message.User("new")), NO_VERSION)

        val stale = listOf(first, second).map { version ->
            assertFailsWith<ConversationVersionConflictException> { writer.save("desk", listOf(Message.User("stale $version")), version) }
        }

        assertEquals(listOf(1L, 2L, NO_VERSION, 3L), listOf(first, second, gap.version, recreated))
        assertEquals(listOf(3L, 3L), stale.map { it.actualVersion })
        assertEquals(VersionedConversation(listOf(Message.User("new")), 3), other.load("desk"))
        assertEquals(3L to 3L, pair("desk"))
    }

    @Test
    fun `two creators after a delete at version 7 serialize, one gets 8 and the other conflicts at 8`(): Unit = runBlocking {
        val store = created()
        var version = NO_VERSION
        repeat(7) { version = store.save("desk", listOf(Message.User("turn $it")), version) }
        delete("desk")
        val together = CountDownLatch(2)
        val creators = List(2) {
            val watched = WatchedDataSource(newDataSource())
            watched.before = { _, sql ->
                if (sql.startsWith("INSERT INTO $highWaterTable")) {
                    together.countDown()
                    together.await(30, TimeUnit.SECONDS)
                }
            }
            store(watched.dataSource)
        }

        val outcomes = creators.mapIndexed { n, creator ->
            async(Dispatchers.IO) { runCatching { creator.save("desk", listOf(Message.User("creator $n")), NO_VERSION) } }
        }.awaitAll()

        assertEquals(7, version)
        assertEquals(listOf(8L), outcomes.mapNotNull { it.getOrNull() })
        val loser = assertIs<ConversationVersionConflictException>(outcomes.mapNotNull { it.exceptionOrNull() }.single())
        assertEquals(NO_VERSION, loser.expectedVersion)
        assertEquals(8, loser.actualVersion)
        assertEquals(8L to 8L, pair("desk"))
        val winner = outcomes.indexOfFirst { it.isSuccess }
        assertEquals(VersionedConversation(listOf(Message.User("creator $winner")), 8), store.load("desk"))
    }

    @Test
    fun `a delete committed inside a save makes it conflict at 0, one committed after it leaves the next creation above the save`(): Unit = runBlocking {
        val store = created()
        store.save("deleted-first", listOf(Message.User("v1")), NO_VERSION)
        store.save("saved-first", listOf(Message.User("v1")), NO_VERSION)

        val gap = WatchedDataSource(newDataSource())
        var deleted = false
        val deleteOnce: (java.sql.Connection, String) -> Unit = { _, sql ->
            val point = if (dialect == JdbcDialect.PostgreSql) "SELECT version FROM $tableName" else "INSERT INTO $highWaterTable"
            if (!deleted && sql.startsWith(point)) {
                delete("deleted-first")
                deleted = true
            }
        }
        if (dialect == JdbcDialect.PostgreSql) gap.after = deleteOnce else gap.before = deleteOnce
        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store(gap.dataSource).save("deleted-first", listOf(Message.User("v2")), 1)
        }

        assertTrue(deleted)
        assertEquals(1, conflict.expectedVersion)
        assertEquals(NO_VERSION, conflict.actualVersion)
        assertEquals(null to 1L, pair("deleted-first"))
        assertEquals(2, store.save("deleted-first", listOf(Message.User("again")), NO_VERSION))

        val concurrent = WatchedDataSource(newDataSource())
        var deleting: Thread? = null
        concurrent.after = { _, sql ->
            if (deleting == null && sql.startsWith("UPDATE $tableName ")) deleting = thread { delete("saved-first") }
        }
        val saved = store(concurrent.dataSource).save("saved-first", listOf(Message.User("v2")), 1)
        deleting!!.join(30_000)

        assertEquals(2, saved)
        assertEquals(null to 2L, pair("saved-first"))
        assertEquals(3, store.save("saved-first", listOf(Message.User("again")), NO_VERSION))
    }

    @Test
    fun `a save cut before any of its statements or its commit leaves both tables as they were, and a resent save after a lost reply conflicts`(): Unit = runBlocking {
        val store = created()
        listOf("updated", "recreated").forEach { id ->
            val first = store.save(id, listOf(Message.User("one")), NO_VERSION)
            store.save(id, listOf(Message.User("two")), first)
        }
        delete("recreated")

        for ((id, expected) in listOf("updated" to 2L, "recreated" to NO_VERSION)) {
            val untouched = snapshot(id)
            var cut = 1
            var committed: WatchedDataSource? = null
            while (committed == null) {
                val cutting = WatchedDataSource(newDataSource())
                var events = 0
                val at = cut
                cutting.before = { connection, sql ->
                    if (++events == at) {
                        connection.close()
                        throw SQLException("the connection was cut before $sql")
                    }
                }
                val outcome = runCatching { store(cutting.dataSource).save(id, listOf(Message.User("cut at $at")), expected) }
                if (outcome.isSuccess) {
                    assertEquals(3, outcome.getOrThrow())
                    committed = cutting
                } else {
                    assertIs<SQLException>(outcome.exceptionOrNull(), "$id cut $at")
                    assertEquals(untouched, snapshot(id), "$id cut before event $at")
                    cut++
                }
            }

            assertEquals(committed.executed.size + 1, cut - 1, "$id: one cut before each statement and before the commit")
            assertEquals(3L to 3L, pair(id))
            val resent = assertFailsWith<ConversationVersionConflictException> {
                store.save(id, listOf(Message.User("cut at $cut")), expected)
            }
            assertEquals(3, resent.actualVersion)
        }
    }

    @Test
    fun `migrateSchema moves version 1 tables to version 2 in one transaction, a cut leaves version 1, and a deleted conversation continues`(): Unit = runBlocking {
        createVersion1Tables()
        insertVersion1Row("desk", 41, encodePayload(listOf(Message.User("kept"))))
        insertVersion1Row("side", 3, encodePayload(listOf(Message.User("side"))))
        val version1 = conversationRows()

        val refused = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertEquals("KAIT-E217", refused.code)
        assertTrue(refused.message!!.contains("records schema version 1") && refused.message!!.contains("migrateSchema"), refused.message)
        assertFalse(exists(highWaterTable))

        var cut = 1
        while (true) {
            val cutting = WatchedDataSource(newDataSource())
            var writes = 0
            val at = cut
            cutting.before = { _, sql ->
                if (!sql.startsWith("SELECT") && ++writes == at) throw SQLException("rolled back before $sql")
            }
            val failure = runCatching { store(cutting.dataSource).migrateSchema() }.exceptionOrNull() ?: break
            assertIs<SQLException>(failure, "cut $at")
            assertEquals(listOf(listOf("conversation", "1")), markerRows(), "cut $at")
            assertFalse(exists(highWaterTable), "cut $at")
            assertEquals(version1, conversationRows(), "cut $at")
            cut++
        }

        assertTrue(cut >= 4, "cuts before the high-water table, its rows, the marker and the commit; got ${cut - 1}")
        val migrated = listOf(listOf("desk", "41"), listOf("side", "3"))
        assertEquals(listOf(listOf("conversation", "2")), markerRows())
        assertEquals(migrated, highWaterRows())
        assertEquals(version1, conversationRows())
        store().migrateSchema()
        assertEquals(listOf(listOf("conversation", "2")), markerRows())
        assertEquals(migrated, highWaterRows())
        assertEquals(version1, conversationRows())

        val store = created()
        delete("desk")
        assertEquals(42, store.save("desk", listOf(Message.User("recreated")), NO_VERSION))
        assertEquals(42, assertFailsWith<ConversationVersionConflictException> { store.save("desk", listOf(Message.User("stale")), 41) }.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("side")), 3), store.load("side"))
    }

    @Test
    fun `tables this version cannot trust are refused and nothing is changed`(): Unit = runBlocking {
        createVersion1Tables()
        val version1 = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertEquals("KAIT-E217", version1.code)
        assertEquals(listOf(listOf("conversation", "1")), markerRows())
        assertFalse(exists(highWaterTable))

        dropTables()
        created().save("desk", listOf(Message.User("kept")), NO_VERSION)
        execute("DROP TABLE $highWaterTable")
        val missing = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertEquals("KAIT-E217", missing.code)
        assertTrue(missing.message!!.contains(highWaterTable), missing.message)
        assertFalse(exists(highWaterTable))
        assertEquals(1L, stored("desk"))

        execute("CREATE TABLE $highWaterTable (conversation_id TEXT NOT NULL, high BIGINT NOT NULL)")
        val keyless = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertEquals("KAIT-E217", keyless.code)
        assertTrue(keyless.message!!.contains(highWaterTable), keyless.message)

        execute("DROP TABLE $highWaterTable", "CREATE TABLE $highWaterTable (conversation_id TEXT NOT NULL PRIMARY KEY, high BIGINT NOT NULL)")
        execute("INSERT INTO $highWaterTable (conversation_id, high) VALUES ('desk', 1), ('negative', -1)")
        val store = created()
        val negative = assertFailsWith<KaitConfigurationException> { store.save("negative", listOf(Message.User("x")), NO_VERSION) }
        assertEquals("KAIT-E227", negative.code)
        assertEquals(null to -1L, pair("negative"))

        execute("INSERT INTO $highWaterTable (conversation_id, high) VALUES ('exhausted', ${Long.MAX_VALUE})")
        val exhausted = assertFailsWith<KaitConfigurationException> { store.save("exhausted", listOf(Message.User("x")), NO_VERSION) }
        assertEquals("KAIT-E227", exhausted.code)
        assertEquals(null to Long.MAX_VALUE, pair("exhausted"))

        for (high in listOf(0L, 5L)) {
            execute("UPDATE $highWaterTable SET high = $high WHERE conversation_id = 'desk'")
            val mismatched = assertFailsWith<KaitConfigurationException> { store.save("desk", listOf(Message.User("x")), 1) }
            assertEquals("KAIT-E227", mismatched.code)
            assertEquals(1L to high, pair("desk"))
            assertEquals(VersionedConversation(listOf(Message.User("kept")), 1), store.load("desk"))
        }

        val unreachable = Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, _, _ ->
            throw SQLException("the database was reached")
        } as DataSource
        val longName = "k".repeat(57)
        listOf<suspend (JdbcConversationStore) -> Unit>({ it.createSchema() }, { it.migrateSchema() }).forEach { call ->
            val tooLong = assertFailsWith<KaitConfigurationException> { call(JdbcConversationStore(unreachable, JdbcDialect.PostgreSql, "app.$longName")) }
            assertEquals("KAIT-E217", tooLong.code)
            assertTrue(tooLong.message!!.contains("63"), tooLong.message)
            assertFailsWith<SQLException> { call(JdbcConversationStore(unreachable, JdbcDialect.PostgreSql, longName.drop(1))) }
        }
    }

    @Test
    fun `a save cancelled before dispatch writes nothing, and one cancelled while blocked or on return leaves the old pair or the new one`(): Unit = runBlocking {
        val store = created()
        store.save("blocked", listOf(Message.User("old")), NO_VERSION)
        store.save("returned", listOf(Message.User("old")), NO_VERSION)

        val worker = Executors.newSingleThreadExecutor()
        val busy = CountDownLatch(1)
        worker.execute { busy.await(30, TimeUnit.SECONDS) }
        val undispatched = WatchedDataSource(newDataSource())
        val queued = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            store(undispatched.dataSource, worker.asCoroutineDispatcher()).save("queued", listOf(Message.User("new")), NO_VERSION)
        }
        queued.cancel()
        busy.countDown()
        queued.join()
        worker.shutdown()
        assertEquals(emptyList(), undispatched.executed)
        assertEquals(null to null, pair("queued"))

        val blockedSource = WatchedDataSource(newDataSource())
        val waiting = CompletableDeferred<Unit>()
        blockedSource.before = { _, sql -> if (sql.startsWith("INSERT INTO $highWaterTable")) waiting.complete(Unit) }
        val blocked = holdingWriteLock("blocked") {
            val save = async(Dispatchers.IO) { store(blockedSource.dataSource).save("blocked", listOf(Message.User("new")), 1) }
            withTimeout(30.seconds) { waiting.await() }
            save.cancel()
            save
        }
        blocked.join()
        assertTrue(blocked.isCancelled)
        val afterBlocked = store.load("blocked")
        val expectedPair = afterBlocked.version to afterBlocked.version
        assertEquals(expectedPair, pair("blocked"))
        assertTrue(
            afterBlocked == VersionedConversation(listOf(Message.User("old")), 1) ||
                afterBlocked == VersionedConversation(listOf(Message.User("new")), 2),
            "$afterBlocked",
        )

        val returning = WatchedDataSource(newDataSource())
        lateinit var job: Job
        returning.after = { _, sql -> if (sql == WatchedDataSource.COMMIT) job.cancel() }
        job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            store(returning.dataSource).save("returned", listOf(Message.User("new")), 1)
        }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(2L to 2L, pair("returned"))
        assertEquals(VersionedConversation(listOf(Message.User("new")), 2), store.load("returned"))
    }

    @Test
    fun `a save aborted for contention on every try conflicts with the last abort suppressed and leaves the high-water row`(): Unit = runBlocking {
        val store = created()
        store.save("desk", listOf(Message.User("kept")), NO_VERSION)
        val attempts = AtomicInteger()
        val aborts = mutableListOf<SQLException>()
        val contended = WatchedDataSource(newDataSource())
        contended.before = { _, sql -> if (sql.startsWith("INSERT INTO $highWaterTable")) attempts.incrementAndGet() }
        contended.after = { _, sql ->
            if (sql.startsWith("UPDATE $highWaterTable")) throw contentionAbort().also { aborts += it }
        }

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store(contended.dataSource).save("desk", listOf(Message.User("lost")), 1)
        }

        assertEquals(CONTENTION_ATTEMPTS, attempts.get())
        assertEquals(CONTENTION_ATTEMPTS, aborts.size)
        assertEquals("KAIT-E124", conflict.code)
        assertEquals(1, conflict.expectedVersion)
        assertEquals(1, conflict.actualVersion)
        assertEquals(listOf<Throwable>(aborts.last()), conflict.suppressed.toList())
        assertEquals(1L to 1L, pair("desk"))
        assertEquals(VersionedConversation(listOf(Message.User("kept")), 1), store.load("desk"))
    }

    @Test
    fun `each conversation id has its own versions, and migrateSchema on version 2 tables changes nothing`(): Unit = runBlocking {
        val store = created()

        val versions = listOf(
            store.save("a", listOf(Message.User("a1")), NO_VERSION),
            store.save("b", listOf(Message.User("b1")), NO_VERSION),
            store.save("a", listOf(Message.User("a2")), 1),
        )
        val before = Triple(markerRows(), highWaterRows(), conversationRows())
        store.migrateSchema()
        store().migrateSchema()

        assertEquals(listOf(1L, 1L, 2L), versions)
        assertEquals(listOf(listOf("a", "2"), listOf("b", "1")), highWaterRows())
        assertEquals(before, Triple(markerRows(), highWaterRows(), conversationRows()))
    }

    @Test
    fun `deleteConversation leaves an empty conversation that no earlier version can bring back, and a new one continues above it`(): Unit = runBlocking {
        val store = created()
        val first = store.save("desk", listOf(Message.User("one")), NO_VERSION)
        val second = store.save("desk", listOf(Message.User("one"), Message.User("two")), first)
        store.save("side", listOf(Message.User("kept")), NO_VERSION)

        store.deleteConversation("desk")

        assertEquals(VersionedConversation(emptyList(), NO_VERSION), store.load("desk"))
        assertEquals(null to 2L, pair("desk"))
        for (version in listOf(first, second)) {
            val late = assertFailsWith<ConversationVersionConflictException> { store().save("desk", listOf(Message.User("late")), version) }
            assertEquals("KAIT-E124", late.code)
            assertEquals(NO_VERSION, late.actualVersion)
        }
        assertEquals(null to 2L, pair("desk"))
        assertEquals(VersionedConversation(listOf(Message.User("kept")), 1), store.load("side"))
        assertEquals(3, store.save("desk", listOf(Message.User("new")), NO_VERSION))
    }

    @Test
    fun `deleteConversation of an id without a conversation changes nothing, also a second time`(): Unit = runBlocking {
        val store = created()
        store.save("desk", listOf(Message.User("one")), NO_VERSION)

        store.deleteConversation("never seen")
        assertEquals(null to null, pair("never seen"))
        assertEquals(1L to 1L, pair("desk"))

        repeat(2) { store.deleteConversation("desk") }
        assertEquals(null to 1L, pair("desk"))
    }

    @Test
    fun `a run that loaded the conversation before it was deleted does not bring it back`(): Unit = runBlocking {
        val store = created()
        store.save("desk", listOf(Message.User("one"), Message.Assistant("first answer")), NO_VERSION)
        val agent = createAgent {
            model = FakeModel {
                store.deleteConversation("desk")
                ModelResponse(Message.Assistant("second answer"), Usage(1, 1), FinishReason.Stop)
            }
            checkpointer = ConversationStoreCheckpointer(store)
        }

        assertFailsWith<ConversationVersionConflictException> { agent.invoke("two", conversationId = "desk") }

        assertEquals(VersionedConversation(emptyList(), NO_VERSION), store.load("desk"))
    }

    @Test
    fun `deleteConversation waits for a save under way and deletes what it wrote`(): Unit = runBlocking {
        val store = created()
        store.save("desk", listOf(Message.User("one")), NO_VERSION)
        val saving = WatchedDataSource(newDataSource())
        var deleting: Thread? = null
        saving.after = { _, sql ->
            if (deleting == null && sql.startsWith("UPDATE $tableName ")) deleting = thread { runBlocking { store().deleteConversation("desk") } }
        }

        val saved = store(saving.dataSource).save("desk", listOf(Message.User("two")), 1)
        deleting!!.join(30_000)

        assertEquals(2, saved)
        assertEquals(null to 2L, pair("desk"))
    }

    @Test
    fun `deleteConversation deletes nothing when the last version is not known`(): Unit = runBlocking {
        val store = created()
        store.save("desk", listOf(Message.User("one")), NO_VERSION)

        for (damage in listOf("UPDATE $highWaterTable SET high = 0", "DELETE FROM $highWaterTable")) {
            execute("$damage WHERE conversation_id = 'desk'")
            val refused = assertFailsWith<KaitConfigurationException> { store.deleteConversation("desk") }
            assertEquals("KAIT-E227", refused.code)
            assertTrue("nothing was deleted" in refused.message!!, refused.message)
            assertEquals(1L, stored("desk"))
        }
    }

    private fun store(source: DataSource = newDataSource(), dispatcher: CoroutineDispatcher = Dispatchers.IO): JdbcConversationStore =
        JdbcConversationStore(source, dialect, tableName, dispatcher)

    private suspend fun created(): JdbcConversationStore = store().also { it.createSchema() }

    private fun contentionAbort(): SQLException = when (dialect) {
        JdbcDialect.PostgreSql -> SQLException("could not serialize access due to concurrent update", "40001")
        JdbcDialect.Sqlite -> SQLException("[SQLITE_BUSY] The database file is locked", null, 5)
    }

    private suspend fun <T> holdingWriteLock(conversationId: String, block: suspend () -> T): T =
        newDataSource().connection.use { connection ->
            if (dialect == JdbcDialect.PostgreSql) {
                connection.autoCommit = false
                connection.createStatement().use {
                    it.executeQuery("SELECT high FROM $highWaterTable WHERE conversation_id = '$conversationId' FOR UPDATE").close()
                }
            } else {
                connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            }
            try {
                block()
            } finally {
                if (dialect == JdbcDialect.PostgreSql) connection.rollback() else connection.createStatement().use { it.execute("ROLLBACK") }
            }
        }

    private fun createVersion1Tables() {
        val (integer, timestamp) = if (dialect == JdbcDialect.Sqlite) "INTEGER" to "TEXT" else "BIGINT" to "TIMESTAMP WITH TIME ZONE"
        execute(
            "CREATE TABLE $tableName (conversation_id TEXT NOT NULL PRIMARY KEY, version $integer NOT NULL, " +
                "payload TEXT NOT NULL, updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP)",
            "CREATE TABLE $markerTable (name TEXT NOT NULL PRIMARY KEY, version INTEGER NOT NULL)",
            "INSERT INTO $markerTable (name, version) VALUES ('conversation', 1)",
        )
    }

    private fun insertVersion1Row(conversationId: String, version: Long, payload: String) {
        newDataSource().connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO $tableName (conversation_id, version, payload, updated_at) VALUES (?, ?, ?, '2026-01-02 03:04:05')",
            ).use { statement ->
                statement.setString(1, conversationId)
                statement.setLong(2, version)
                statement.setString(3, payload)
                statement.executeUpdate()
            }
        }
    }

    private fun dropTables() = execute(*listOf(tableName, highWaterTable, markerTable).map { "DROP TABLE IF EXISTS $it" }.toTypedArray())

    private fun delete(conversationId: String) = execute("DELETE FROM $tableName WHERE conversation_id = '$conversationId'")

    private fun execute(vararg statements: String) {
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
        }
    }

    private fun rows(sql: String): List<List<String?>> =
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { row ->
                    buildList { while (row.next()) add((1..row.metaData.columnCount).map { row.getString(it) }) }
                }
            }
        }

    private fun exists(table: String): Boolean = runCatching { rows("SELECT 1 FROM $table WHERE 1 = 0") }.isSuccess

    private fun markerRows() = rows("SELECT name, version FROM $markerTable")

    private fun highWaterRows() = rows("SELECT conversation_id, high FROM $highWaterTable ORDER BY conversation_id")

    private fun conversationRows() = rows("SELECT conversation_id, version, payload, updated_at FROM $tableName ORDER BY conversation_id")

    private fun stored(conversationId: String): Long? =
        rows("SELECT version FROM $tableName WHERE conversation_id = '$conversationId'").singleOrNull()?.single()?.toLong()

    private fun highWater(conversationId: String): Long? =
        rows("SELECT high FROM $highWaterTable WHERE conversation_id = '$conversationId'").singleOrNull()?.single()?.toLong()

    private fun pair(conversationId: String): Pair<Long?, Long?> = stored(conversationId) to highWater(conversationId)

    private fun snapshot(conversationId: String) =
        rows("SELECT version, payload FROM $tableName WHERE conversation_id = '$conversationId'") to highWater(conversationId)
}
