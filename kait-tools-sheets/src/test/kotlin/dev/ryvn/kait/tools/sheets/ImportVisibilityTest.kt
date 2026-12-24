@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.tools.sql.ReadOnlyDatabase
import dev.ryvn.kait.tools.sql.sqlTools
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What somebody else sees of the database while an import is open: through the SQL tools, and in a plain copy of the
 * file. The import must look the same as no import until it is complete. Two other designs, one transaction in the
 * final file with a rollback journal or a write-ahead log, are run through the same check and do not pass it.
 */
class ImportVisibilityTest {
    @TempDir
    lateinit var directory: Path

    private val database: Path get() = directory.resolve("data.db")

    /** What a reader and a copy show: `rows` of `value`, or why they show nothing. */
    private data class Seen(val reader: String, val copy: String)

    private fun seen(): Seen {
        val copy = Files.createTempDirectory(directory, "copy").resolve("copy.db")
        if (database.exists()) Files.copy(database, copy)
        return Seen(reader = read(database), copy = read(copy))
    }

    private fun read(file: Path): String {
        if (!file.exists()) return NO_FILE
        val database = try {
            ReadOnlyDatabase.sqlite(file)
        } catch (e: KaitConfigurationException) {
            return "no database: ${e.cause?.message}"
        }
        val kit = Kit(Unit) { sqlTools(timeout = 1.seconds) { database } }
        return try {
            runBlocking { kit.call("sql_query") { put("sql", "SELECT count(*), min(n), max(n) FROM data") } }.lines().last()
        } catch (e: ToolException) {
            e.message.orEmpty().substringAfter("nothing: ").substringBefore(".")
        } catch (e: java.sql.SQLException) {
            "damaged: ${e.message}"
        }
    }

    /** How an import writes [NEW_ROWS] rows of 2, calling its parameter once every row is written and none is committed. */
    private fun interface Design {
        fun import(whileOpen: () -> Unit)
    }

    private val temporaryFileThenMove = Design { whileOpen ->
        val upload = directory.text("upload.csv", "n\n" + "2\n".repeat(NEW_ROWS))
        val limits = Limits(100_000_000, 100_000_000, 1_000_000)
        val budget = Budget(limits, 1.minutes, EmptyCoroutineContext)
        SqliteImport(database, replace = database.exists(), budget, beforeCommit = whileOpen).run(upload, CsvFile(upload, budget))
    }

    private fun inPlace(journal: String) = Design { whileOpen ->
        connect().use { connection ->
            connection.execute("PRAGMA journal_mode = $journal", "PRAGMA cache_size = 10")
            connection.autoCommit = false
            connection.execute("DROP TABLE IF EXISTS data", "CREATE TABLE data (n INTEGER) STRICT")
            connection.prepareStatement("INSERT INTO data VALUES (2)").use { insert -> repeat(NEW_ROWS) { insert.executeUpdate() } }
            whileOpen()
            connection.commit()
            committed = seen()
        }
    }

    /** What is seen right after the commit of an in-place design, while its connection is still open. */
    private var committed: Seen? = null

    private fun connect(): Connection = DriverManager.getConnection("jdbc:sqlite:$database")

    private fun Connection.execute(vararg sql: String) = createStatement().use { statement -> sql.forEach(statement::execute) }

    private fun oldDatabase() = connect().use {
        it.execute(
            "CREATE TABLE data (n INTEGER) STRICT",
            "WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM r WHERE i < $OLD_ROWS) INSERT INTO data SELECT 1 FROM r",
        )
    }

    private fun whileOpen(design: Design): Seen {
        var seen: Seen? = null
        design.import { seen = seen() }
        return seen!!
    }

    private fun requireWhole(design: Design) {
        assertEquals(Seen(NO_FILE, NO_FILE), whileOpen(design), "a first import")
        Files.delete(database)
        oldDatabase()
        assertEquals(Seen(OLD, OLD), whileOpen(design), "an import over an old database")
        assertEquals(Seen(NEW, NEW), committed ?: seen(), "after the import")
    }

    @Test
    fun `an open import is not seen by a reader or a copy`() {
        requireWhole(temporaryFileThenMove)
        assertEquals(Seen(NEW, NEW), seen())
    }

    @Test
    fun `the same check fails for one transaction in the final file`() {
        for (journal in listOf("DELETE", "WAL")) {
            assertFailsWith<AssertionError>(journal) { requireWhole(inPlace(journal)) }
            directory.toFile().listFiles()!!.filter { it.name.startsWith("data.db") }.forEach { it.delete() }
            committed = null
        }
    }

    @Test
    fun `with a rollback journal a reader is locked out and a copy is damaged or holds half of each`() {
        val first = whileOpen(inPlace("DELETE"))
        assertContains(first.reader, "another process is writing to the database")
        assertContains(first.copy, "no database: ")
        Files.delete(database)
        oldDatabase()

        val open = whileOpen(inPlace("DELETE"))

        assertContains(open.reader, "another process is writing to the database")
        // The copy opens without an error, and its table holds old and new rows side by side.
        assertTrue(Regex("\\[\\d+,1,2]").matches(open.copy), open.copy)
        assertEquals(Seen(NEW, NEW), committed)
    }

    @Test
    fun `with a write-ahead log a reader is right and a copy of the file misses what was committed`() {
        val first = whileOpen(inPlace("WAL"))
        assertEquals(Seen("no such table: data", "no such table: data"), first)
        assertEquals(Seen(NEW, "no such table: data"), committed)
        directory.toFile().listFiles()!!.filter { it.name.startsWith("data.db") }.forEach { it.delete() }
        oldDatabase()

        val open = whileOpen(inPlace("WAL"))

        assertEquals(Seen(OLD, OLD), open)
        assertEquals(Seen(NEW, OLD), committed)
    }

    @Test
    fun `readers and copies during many replacing imports see only whole databases`() {
        oldDatabase()
        val done = AtomicBoolean()
        val odd = mutableListOf<Seen>()
        var looks = 0
        val watcher = thread {
            while (!done.get()) {
                looks++
                val seen = seen()
                if (seen.reader !in WHOLE || seen.copy !in WHOLE) odd += seen
            }
        }
        repeat(30) { temporaryFileThenMove.import {} }
        done.set(true)
        watcher.join()

        assertEquals(emptyList(), odd)
        assertTrue(looks > 5, "$looks looks")
    }

    @Test
    fun `a reader that opened the old database before the move goes on reading it`() {
        oldDatabase()
        connect().use { reader ->
            reader.createStatement().use { statement ->
                statement.executeQuery("SELECT n FROM data").use { rows ->
                    rows.next()
                    temporaryFileThenMove.import {}
                    val rest = generateSequence { if (rows.next()) rows.getInt(1) else null }.toList()
                    assertEquals(List(OLD_ROWS - 1) { 1 }, rest)
                }
            }
        }
        assertEquals(NEW, read(database))
    }

    private companion object {
        const val NEW_ROWS = 20_000
        const val NO_FILE = "no file"
        const val OLD_ROWS = 5_000
        const val OLD = "[$OLD_ROWS,1,1]"
        const val NEW = "[$NEW_ROWS,2,2]"
        val WHOLE = setOf(OLD, NEW)
    }
}
