@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcFileStore
import dev.ryvn.kait.store.jdbc.undertest.READS_PLAIN_COLUMNS
import dev.ryvn.kait.test.FileStoreContract
import org.junit.jupiter.api.Tag
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource

private val fileTables = listOf("files", "file_chunks", "schema")

/** The nine rules of a file store, over a database. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcFileStoreContractTest : FileStoreContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    override fun createStore(clock: Clock): FileStore =
        JdbcFileStore(newDataSource(), dialect, tablePrefix, clock).also { runBlocking { it.createSchema() } }

    override fun openSameStorage(clock: Clock): FileStore = JdbcFileStore(newDataSource(), dialect, tablePrefix, clock)
}

class SqliteFileStoreContractTest : JdbcFileStoreContractTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-files").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "files-${System.identityHashCode(this@SqliteFileStoreContractTest)}.db").path}" }

    override fun disposeStore() {
        directory.deleteRecursively()
    }
}

class PostgresFileStoreContractTest : JdbcFileStoreContractTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_f") + "_"

    override fun createStore(clock: Clock): FileStore {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL file store contract")
        return super.createStore(clock)
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStore() {
        PostgresTestDatabase.dropTables(*fileTables.map { tablePrefix + it }.toTypedArray())
    }
}

/** What is particular to the JDBC file store: its tables, a connection lost half way, and what deleting a run does to its files. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcFileStoreTest {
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

    private fun files(source: DataSource = newDataSource(), prefix: String = tablePrefix) = JdbcFileStore(source, dialect, prefix)

    private fun executions(source: DataSource = newDataSource()) = JdbcExecutionStore(source, dialect, tablePrefix)

    private fun bytesOf(seed: Int, size: Int): ByteArray = ByteArray(size).also { java.util.Random(seed.toLong()).nextBytes(it) }

    private fun partOf(bytes: ByteArray): FileContentPart =
        FileContentPart(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, bytes.size.toLong(), "application/octet-stream")

    private suspend fun FileStore.put(runId: String, bytes: ByteArray): FileContentPart = partOf(bytes).also { save(runId, it) { ByteArrayInputStream(bytes) } }

    private suspend fun FileStore.read(runId: String, id: String): ByteArray? = open(runId, id)?.let { withContext(Dispatchers.IO) { it.use { stream -> stream.readBytes() } } }

    private fun count(sql: String): Int = newDataSource().connection.use { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(sql).use { row -> row.next(); row.getInt(1) } }
    }

    private fun exists(table: String): Boolean = runCatching { count("SELECT COUNT(*) FROM $tablePrefix$table") }.isSuccess

    private suspend fun finishedRun(store: JdbcExecutionStore, runId: String, status: RunStatus = RunStatus.Finished) {
        store.saveRun(runId, status, empty, RunSnapshot.NO_VERSION)
    }

    @Test
    fun `createSchema makes the two tables and the schema row, and a second call changes nothing`() = runBlocking<Unit> {
        val store = files()

        store.createSchema()
        val part = store.put("run-1", bytesOf(1, 10))
        files().createSchema()

        assertEquals(1, count("SELECT version FROM ${tablePrefix}schema WHERE name = 'files'"))
        assertEquals(1, count("SELECT COUNT(*) FROM ${tablePrefix}schema"))
        assertContentEquals(bytesOf(1, 10), files().read("run-1", part.id))
        assertTrue(store.schema.any { "${tablePrefix}file_chunks" in it } && store.schema.any { "${tablePrefix}files" in it }, store.schema.toString())
    }

    @Test
    @Tag(READS_PLAIN_COLUMNS)
    fun `a file is stored in rows of 1 MiB, the last one shorter, and a file of no bytes has no row of bytes`() = runBlocking<Unit> {
        val store = files().also { it.createSchema() }

        val large = store.put("run-1", bytesOf(2, 3 * mebibyte + 17))
        val exact = store.put("run-1", bytesOf(3, mebibyte))
        val none = store.put("run-1", ByteArray(0))

        fun chunks(id: String) = count("SELECT COUNT(*) FROM ${tablePrefix}file_chunks WHERE run_id = 'run-1' AND id = '$id'")
        assertEquals(4, chunks(large.id))
        assertEquals(1, chunks(exact.id))
        assertEquals(0, chunks(none.id))
        val length = if (dialect == JdbcDialect.Sqlite) "length(bytes)" else "octet_length(bytes)"
        assertEquals(mebibyte, count("SELECT MAX($length) FROM ${tablePrefix}file_chunks"))
        assertEquals(17, count("SELECT MIN($length) FROM ${tablePrefix}file_chunks WHERE id = '${large.id}'"))
        assertContentEquals(ByteArray(0), store.read("run-1", none.id))
    }

    @Test
    fun `createSchema of the execution store on a new database makes the file tables, and a file is kept at once`() = runBlocking<Unit> {
        executions().createSchema()

        val part = files().put("run-1", bytesOf(3, 2 * mebibyte + 1))

        assertContentEquals(bytesOf(3, 2 * mebibyte + 1), files().read("run-1", part.id))
        assertEquals(1, count("SELECT version FROM ${tablePrefix}schema WHERE name = 'files'"))
        executions().createSchema()
        files().createSchema()
        assertContentEquals(bytesOf(3, 2 * mebibyte + 1), files().read("run-1", part.id), "after a second createSchema of each store")
    }

    @Test
    fun `the schema of the execution store, applied by hand, makes everything createSchema makes - a file is kept at once`() = runBlocking<Unit> {
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement -> executions().schema.forEach { statement.execute(it) } }
        }

        val part = files().put("run-1", bytesOf(4, 70_000))

        assertContentEquals(bytesOf(4, 70_000), files().read("run-1", part.id))
        assertEquals(1, count("SELECT version FROM ${tablePrefix}schema WHERE name = 'files'"))
        executions().createSchema()
        assertEquals(executions().schema.filter { "files" in it || "file_chunks" in it }, files().schema.drop(1), "one text: the file statements are the file store's")
    }

    @Test
    fun `the execution store offers the file store over its own tables`() = runBlocking<Unit> {
        val execution = executions().also { it.createSchema() }

        val offered = execution.fileStore
        val part = offered.put("run-1", bytesOf(6, 70_000))

        assertSame(offered, execution.fileStore, "the same store on every call")
        assertEquals(tablePrefix, assertIs<JdbcFileStore>(offered).tablePrefix)
        assertContentEquals(bytesOf(6, 70_000), files().read("run-1", part.id), "read by a file store made by hand on the same tables")
    }

    @Test
    fun `beside tables a later version made neither createSchema nor migrateSchema makes the file tables`() = runBlocking<Unit> {
        executions().createSchema()
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE ${tablePrefix}file_chunks")
                statement.execute("DROP TABLE ${tablePrefix}files")
                statement.execute("DELETE FROM ${tablePrefix}schema WHERE name = 'files'")
                statement.execute("UPDATE ${tablePrefix}schema SET version = 9 WHERE name = 'execution'")
            }
        }

        executions().createSchema()
        executions().migrateSchema()

        assertTrue(!exists("files") && !exists("file_chunks"), "the file tables of a later version are that version's to make")
        assertEquals(0, count("SELECT COUNT(*) FROM ${tablePrefix}schema WHERE name = 'files'"))
    }

    @Test
    fun `without its tables every call is refused with KAIT-E217 and the line that makes them`() = runBlocking<Unit> {
        val store = files()
        val bytes = bytesOf(4, 10)
        val calls = listOf<suspend () -> Any?>(
            { store.save("run-1", partOf(bytes)) { ByteArrayInputStream(bytes) } },
            { store.open("run-1", partOf(bytes).id) },
            { store.delete("run-1") },
            { store.saved(Instant.MAX) },
        )

        for (call in calls) {
            val refused = assertFailsWith<KaitConfigurationException> { call() }
            assertEquals("KAIT-E217", refused.code)
            val message = refused.message.orEmpty()
            assertTrue("createSchema()" in message && "migrateSchema()" in message && "${tablePrefix}files" in message, message)
        }
        assertTrue(!exists("files") && !exists("file_chunks"), "a refused call makes no table")
    }

    @Test
    fun `migrateSchema of the execution store makes the file tables beside its own, keeps what is stored, and can be called again`() = runBlocking<Unit> {
        val execution = executions().also { it.createSchema() }
        finishedRun(execution, "run-1", RunStatus.Running)

        execution.migrateSchema()
        val part = files().put("run-1", bytesOf(5, 2 * mebibyte))
        executions().migrateSchema()
        executions().createSchema()
        files().createSchema()

        assertContentEquals(bytesOf(5, 2 * mebibyte), files().read("run-1", part.id))
        assertEquals(RunStatus.Running, executions().loadRun("run-1")!!.run.status)
        assertEquals(1, count("SELECT version FROM ${tablePrefix}schema WHERE name = 'files'"))
        assertEquals(3, count("SELECT COUNT(*) FROM ${tablePrefix}schema"), "the rows execution, execution_reads and files")
    }

    @Test
    fun `a save whose connection is lost at any row or at the commit leaves no file, and the next save stores it`() = runBlocking<Unit> {
        files().createSchema()
        val bytes = bytesOf(6, 3 * mebibyte + 17)
        val part = partOf(bytes)
        val cuts = listOf("INSERT INTO ${tablePrefix}files" to 1, "INSERT INTO ${tablePrefix}file_chunks" to 1, "INSERT INTO ${tablePrefix}file_chunks" to 3, WatchedDataSource.COMMIT to 1)

        for ((statement, occurrence) in cuts) {
            val watched = WatchedDataSource(newDataSource())
            val seen = AtomicInteger()
            watched.before = { connection, sql ->
                if ((sql == statement || sql.startsWith("$statement ")) && seen.incrementAndGet() == occurrence) {
                    runCatching { connection.close() }
                    throw SQLException("the connection was lost before $statement number $occurrence", "08006")
                }
            }

            assertFailsWith<SQLException>("cut before $statement number $occurrence") { files(watched.dataSource).save("run-1", part) { ByteArrayInputStream(bytes) } }

            assertEquals(occurrence, seen.get(), "the cut before $statement number $occurrence was reached")
            assertNull(files().open("run-1", part.id), "after a cut before $statement number $occurrence")
            assertEquals(0, count("SELECT COUNT(*) FROM ${tablePrefix}file_chunks"), "rows of bytes after a cut before $statement number $occurrence")
            assertEquals(emptyList(), files().saved(Instant.MAX))
        }
        files().save("run-1", part) { ByteArrayInputStream(bytes) }
        assertContentEquals(bytes, files().read("run-1", part.id))
    }

    @Test
    fun `a save whose commit arrived and whose answer was lost left the whole file, and saving again changes nothing`() = runBlocking<Unit> {
        files().createSchema()
        val bytes = bytesOf(7, mebibyte + 5)
        val part = partOf(bytes)
        val watched = WatchedDataSource(newDataSource())
        val commits = AtomicInteger()
        watched.after = { connection, sql ->
            if (sql == WatchedDataSource.COMMIT && commits.incrementAndGet() == 1) {
                runCatching { connection.close() }
                throw SQLException("the answer to the commit was lost", "08006")
            }
        }

        assertFailsWith<SQLException> { files(watched.dataSource).save("run-1", part) { ByteArrayInputStream(bytes) } }

        assertContentEquals(bytes, files().read("run-1", part.id))
        files().save("run-1", part) { error("the file is there: its content is not read again") }
        assertEquals(1, files().saved(Instant.MAX).size)
    }

    @Test
    fun `a file deleted while it is read ends the read with an exception, not with a shorter file`() = runBlocking<Unit> {
        val store = files().also { it.createSchema() }
        val part = store.put("run-1", bytesOf(9, 2 * mebibyte + 5))

        val stream = store.open("run-1", part.id)!!
        val first = withContext(Dispatchers.IO) { stream.readNBytes(mebibyte) }
        assertEquals(mebibyte, first.size)
        assertEquals(1, store.delete("run-1"))

        val failure = assertFailsWith<java.io.IOException> { withContext(Dispatchers.IO) { stream.use { it.readBytes() } } }
        assertTrue("deleted while it was read" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a save holds its transaction while it reads its content, and on SQLite every other write waits for it`() = runBlocking<Unit> {
        val store = files().also { it.createSchema() }
        val slow = bytesOf(20, 3_000)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val paused = object : ByteArrayInputStream(slow) {
            override fun readNBytes(buffer: ByteArray, offset: Int, length: Int): Int {
                reading.countDown()
                release.await(60, TimeUnit.SECONDS)
                return super.readNBytes(buffer, offset, length)
            }
        }

        val saving = launch(Dispatchers.IO) { store.save("run-1", partOf(slow)) { paused } }
        assertTrue(withContext(Dispatchers.IO) { reading.await(30, TimeUnit.SECONDS) }, "the save never read its content")
        val other = async(Dispatchers.IO) { runCatching { files().put("run-2", bytesOf(21, 100)) } }
        val wentThrough = withTimeoutOrNull(if (dialect == JdbcDialect.Sqlite) 1_000 else 30_000) { other.await().isSuccess } == true
        release.countDown()
        saving.join()
        other.await()

        assertEquals(dialect != JdbcDialect.Sqlite, wentThrough, "another save while the first one reads its content")
        assertContentEquals(slow, store.read("run-1", partOf(slow).id))
    }

    @Test
    fun `a prefix that is no plain identifier is refused`() {
        assertFailsWith<IllegalArgumentException> { JdbcFileStore(newDataSource(), dialect, "kait_; DROP TABLE x") }
    }
}

class SqliteFileStoreTest : JdbcFileStoreTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-filestore").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "files.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresFileStoreTest : JdbcFileStoreTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_g") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL file store tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTablesOf(tablePrefix)
    }
}
