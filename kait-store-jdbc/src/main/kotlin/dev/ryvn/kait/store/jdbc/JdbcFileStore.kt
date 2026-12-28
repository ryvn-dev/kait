package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.SavedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import javax.sql.DataSource

/**
 * Experimental: a [FileStore] in two tables over plain JDBC, `<prefix>files` with one row for each file and
 * `<prefix>file_chunks` with its bytes in rows of 1 MiB, so no file is ever in memory whole. A save is one transaction:
 * the file is there with its last row or not at all. With the prefix of a [JdbcExecutionStore] on the same database
 * the tables are made by that store's `createSchema()` and `migrateSchema()`, and its `deleteFinishedRuns` deletes the
 * files of the runs it deletes; on its own, call [createSchema] at start-up. [open] reads each row of bytes on a connection of its own, so
 * a slow reader holds none; give it a pooled data source. `savedAt` is [clock]'s time on the host that saved. With a
 * `codec` ([StoredContentCodec]) the bytes go through it, row by row; a file's id, the SHA-256 of its bytes, and its length
 * stay readable. A row the codec cannot read fails the read with an [IOException] whose cause is KAIT-E259.
 */
@ExperimentalKaitApi
public class JdbcFileStore @JvmOverloads public constructor(
    private val dataSource: DataSource,
    /** SQL dialect of the database behind the data source. */
    public val dialect: JdbcDialect,
    /** Prefix of the table names, optionally schema-qualified, letters, digits and underscores only; default `kait_`. */
    public val tablePrefix: String = "kait_",
    private val clock: Clock = Clock.systemUTC(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** What the bytes of files go through, the one the [JdbcExecutionStore] on these tables has; null writes them as they are. */
    codec: StoredContentCodec?,
) : FileStore {

    /** A store that writes files as they are; pass `codec` to have them encrypted. */
    @JvmOverloads
    public constructor(
        dataSource: DataSource,
        dialect: JdbcDialect,
        tablePrefix: String = "kait_",
        clock: Clock = Clock.systemUTC(),
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(dataSource, dialect, tablePrefix, clock, dispatcher, null)

    init {
        require(filePrefixPattern.matches(tablePrefix)) {
            "tablePrefix '$tablePrefix' is not a plain SQL identifier prefix. Pass letters, digits and underscores, " +
                "optionally schema-qualified, such as kait_ or app.kait_."
        }
    }

    private val content = StoredContent(codec) { tablePrefix + it.table }
    private val transactions = JdbcTransactions(dataSource, dialect)
    private val tables = FileTables(tablePrefix, dialect, transactions)
    private val files = tables.files
    private val chunks = tables.chunks

    private val insertFileSql = "INSERT INTO $files (run_id, id, bytes, saved_ms) VALUES (?, ?, ?, ?) ON CONFLICT (run_id, id) DO NOTHING"
    private val insertChunkSql = "INSERT INTO $chunks (run_id, id, at, bytes) VALUES (?, ?, ?, ?)"
    private val selectFileSql = "SELECT bytes FROM $files WHERE run_id = ? AND id = ?"
    private val selectChunkSql = "SELECT bytes FROM $chunks WHERE run_id = ? AND id = ? AND at = ?"
    private val deleteChunksSql = "DELETE FROM $chunks WHERE run_id = ? AND id = ?"
    private val deleteFileSql = "DELETE FROM $files WHERE run_id = ? AND id = ?"
    private val savedSql = "SELECT run_id, id, saved_ms FROM $files WHERE saved_ms < ? ORDER BY saved_ms, run_id, id LIMIT ?"
    private val savedAfterSql =
        "SELECT run_id, id, saved_ms FROM $files WHERE saved_ms < ? AND (saved_ms > ? OR (saved_ms = ? AND (run_id > ? OR (run_id = ? AND id > ?)))) " +
            "ORDER BY saved_ms, run_id, id LIMIT ?"

    /**
     * Statements in [dialect], in order: `CREATE TABLE IF NOT EXISTS` for the schema marker and the two tables, the
     * index, and the marker row `files`. Run them with your migration tool when the application may not create tables.
     */
    public val schema: List<String> = tables.schema

    /**
     * Runs [schema] in one transaction, creating nothing that exists, and checks the tables: a table without the
     * columns this version writes, or a marker row `files` with another version, throws [KaitConfigurationException]
     * KAIT-E217 and nothing is created. Other failures throw the driver's [SQLException].
     */
    public suspend fun createSchema() {
        withContext(dispatcher) {
            transactions.run { connection ->
                transactions.lockForWriting(connection, tables.marker)
                tables.create(connection)
            }
        }
    }

    /** [createSchema] for Java and for other code that blocks: the thread that calls waits until the tables are there. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun createSchemaBlocking(): Unit = runBlocking { createSchema() }

    override suspend fun save(runId: String, file: FileContentPart, content: () -> InputStream) {
        val job = currentCoroutineContext().job
        withContext(dispatcher) {
            transactions.run(failed = ::refuseWithoutTables) { connection ->
                val inserted = connection.prepareStatement(insertFileSql).use { statement ->
                    statement.setString(1, runId)
                    statement.setString(2, file.id)
                    statement.setLong(3, file.bytes)
                    statement.setLong(4, clock.millis())
                    statement.executeUpdate()
                }
                if (inserted == 1) {
                    content().use { stream -> writeChunks(connection, runId, file, stream, job) }
                    if (!job.isActive) throw CancellationException("The save of file ${file.id} was cancelled, so nothing was stored.")
                }
            }
        }
    }

    /** Writes [stream] as rows of [CHUNK_BYTES]; other bytes than [file] names throw, and the transaction is rolled back. */
    private fun writeChunks(connection: Connection, runId: String, file: FileContentPart, stream: InputStream, job: Job) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK_BYTES)
        var written = 0L
        var at = 0
        connection.prepareStatement(insertChunkSql).use { statement ->
            while (true) {
                val read = stream.readNBytes(buffer, 0, CHUNK_BYTES)
                if (read <= 0) break
                written += read
                require(written <= file.bytes) { lengthRefused(file) }
                if (!job.isActive) throw CancellationException("The save of file ${file.id} was cancelled, so nothing was stored.")
                digest.update(buffer, 0, read)
                statement.setString(1, runId)
                statement.setString(2, file.id)
                statement.setInt(3, at)
                statement.setBytes(4, this.content.encode(buffer, read, placeOf(runId, file.id, at)))
                at++
                statement.executeUpdate()
            }
        }
        require(written == file.bytes) { lengthRefused(file) }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        require(hash == file.id) { "The content has the SHA-256 $hash and the part names ${file.id}, so nothing was stored. Pass the bytes the part was made from." }
    }

    private fun placeOf(runId: String, id: String, at: Int) = StoredPlace("file_chunks", "bytes", listOf(runId, id, at.toString()))

    private fun lengthRefused(file: FileContentPart): String =
        "The content of file ${file.id} is not the ${file.bytes} bytes its part names, so nothing was stored. Pass the bytes the part was made from."

    override suspend fun open(runId: String, id: String): InputStream? = withContext(dispatcher) {
        val bytes = transactions.run(failed = ::refuseWithoutTables) { connection ->
            connection.prepareStatement(selectFileSql).use { statement ->
                statement.setString(1, runId)
                statement.setString(2, id)
                statement.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
            }
        }
        bytes?.let { ChunkStream(runId, id, it) }
    }

    override suspend fun delete(runId: String, ids: Set<String>?): Int = withContext(dispatcher) {
        transactions.run(failed = ::refuseWithoutTables) { connection ->
            if (ids == null) {
                tables.deleteRun(connection, runId)
            } else {
                ids.sumOf { id ->
                    connection.prepareStatement(deleteChunksSql).use { it.setString(1, runId); it.setString(2, id); it.executeUpdate() }
                    connection.prepareStatement(deleteFileSql).use { it.setString(1, runId); it.setString(2, id); it.executeUpdate() }
                }
            }
        }
    }

    override suspend fun saved(before: Instant, after: SavedFile?, limit: Int): List<SavedFile> {
        require(limit > 0) { "limit must be positive; got $limit." }
        return withContext(dispatcher) {
            transactions.run(failed = ::refuseWithoutTables) { connection ->
                connection.prepareStatement(if (after == null) savedSql else savedAfterSql).use { statement ->
                    var at = 1
                    statement.setLong(at++, millisOf(before))
                    if (after != null) {
                        val afterMs = millisOf(after.savedAt)
                        statement.setLong(at++, afterMs)
                        statement.setLong(at++, afterMs)
                        statement.setString(at++, after.runId)
                        statement.setString(at++, after.runId)
                        statement.setString(at++, after.id)
                    }
                    statement.setInt(at, limit)
                    statement.executeQuery().use { row ->
                        buildList { while (row.next()) add(SavedFile(row.getString(1), row.getString(2), Instant.ofEpochMilli(row.getLong(3)))) }
                    }
                }
            }
        }
    }

    private fun millisOf(instant: Instant): Long = when {
        instant.epochSecond > Long.MAX_VALUE / 1000 - 1 -> Long.MAX_VALUE
        instant.epochSecond < Long.MIN_VALUE / 1000 + 1 -> Long.MIN_VALUE
        else -> instant.toEpochMilli()
    }

    /** Turns [failure] into KAIT-E217 when the tables are not there; any other failure is thrown as it came. */
    private fun refuseWithoutTables(failure: SQLException): Nothing {
        val there = try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                tables.exist(connection).also { connection.rollback() }
            }
        } catch (unreadable: SQLException) {
            failure.addSuppressed(unreadable)
            true
        }
        if (there) throw failure
        throw KaitConfigurationException(
            "KAIT-E217",
            "The file store found no tables $files and ${chunks}, so nothing was stored or read. With a JdbcExecutionStore on this " +
                "database and prefix, call its createSchema() at start-up, which makes them, or its migrateSchema() once for tables an " +
                "earlier version made; for a file store of its own, call JdbcFileStore.createSchema() at start-up.",
            failure,
        )
    }

    /** The bytes of one file, one row of [CHUNK_BYTES] in memory at a time, each read on a connection of its own. */
    private inner class ChunkStream(private val runId: String, private val id: String, private val bytes: Long) : InputStream() {
        private var chunk = ByteArray(0)
        private var inChunk = 0
        private var next = 0
        private var served = 0L

        private fun fill(): Boolean {
            if (inChunk < chunk.size) return true
            if (served >= bytes) return false
            val stored = try {
                dataSource.connection.use { connection ->
                    connection.prepareStatement(selectChunkSql).use { statement ->
                        statement.setString(1, runId)
                        statement.setString(2, id)
                        statement.setInt(3, next)
                        statement.executeQuery().use { row -> if (row.next()) row.getBytes(1) else null }
                    }
                }
            } catch (failure: SQLException) {
                throw IOException("File $id could not be read from $chunks: ${failure.message}", failure)
            } ?: throw IOException("File $id is no longer kept: it was deleted while it was read.")
            chunk = try {
                content.decode(stored, minOf(CHUNK_BYTES.toLong(), bytes - next.toLong() * CHUNK_BYTES).toInt(), placeOf(runId, id, next))
            } catch (refused: KaitConfigurationException) {
                throw IOException("File $id could not be read from $chunks: ${refused.message}", refused)
            }
            next++
            inChunk = 0
            return chunk.isNotEmpty()
        }

        override fun read(): Int {
            if (!fill()) return -1
            served++
            return chunk[inChunk++].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!fill()) return -1
            val count = minOf(length, chunk.size - inChunk)
            chunk.copyInto(buffer, offset, inChunk, inChunk + count)
            inChunk += count
            served += count
            return count
        }
    }

    private companion object {
        const val CHUNK_BYTES = 1024 * 1024
    }
}

private val filePrefixPattern = Regex("([A-Za-z_][A-Za-z0-9_]*\\.)?[A-Za-z_][A-Za-z0-9_]*")
