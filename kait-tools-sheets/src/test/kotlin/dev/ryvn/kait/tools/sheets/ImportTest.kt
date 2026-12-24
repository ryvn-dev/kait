@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipFile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.path.exists
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class ImportTest {
    @TempDir
    lateinit var directory: Path

    private val database: Path get() = directory.resolve("out.db")

    private fun import(file: Path, replace: Boolean = false): List<SheetImport> = runBlocking { SheetFile.open(file).importTo(database, replace) }

    private fun refusal(call: () -> Unit): KaitConfigurationException =
        assertFailsWith<KaitConfigurationException> { call() }.also { assertFalse(directory.toString() in it.message.orEmpty(), it.message) }

    private fun schema() = database.query("SELECT sql FROM sqlite_schema ORDER BY rowid").map { it.single() }

    @Test
    fun `every sheet becomes a table and the result says what came of it`() {
        val file = directory.salesWorkbook()

        val imports = import(file)

        assertEquals(
            "[SheetImport(sheet=Sales, table=Sales, rows=3, renamed=[(Unit Price, Unit_Price)], cellsWithoutValue=0), " +
                "SheetImport(sheet=Notes, table=Notes, rows=1, renamed=[], cellsWithoutValue=0)]",
            imports.toString(),
        )
        assertEquals(listOf("CREATE TABLE \"Sales\" (\"region\" TEXT, \"amount\" REAL, \"Unit_Price\" INTEGER) STRICT", "CREATE TABLE \"Notes\" (\"note\" TEXT) STRICT"), schema())
        assertEquals(listOf(listOf<Any?>("North", 10.5, 3), listOf<Any?>("South", 20.0, null), listOf<Any?>("North", 5.0, 7)), database.query("SELECT * FROM Sales"))
        assertEquals(listOf("book.xlsx", "out.db"), directory.names())
    }

    @Test
    fun `only the user of the process may read the database`() {
        import(directory.salesWorkbook())

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(database)))
    }

    @Test
    fun `a value goes in with the type of its column and loses nothing`() {
        val csv = "id,zip,price,when,long,code,big\n1,00123,1.5,2024-01-31,12345678901234567890,1,9007199254740993\n2,10115,2,,1,x,0.5\n"

        val import = import(directory.text("orders.csv", csv)).single()

        assertEquals("data", import.table)
        assertEquals("CREATE TABLE \"data\" (\"id\" INTEGER, \"zip\" TEXT, \"price\" REAL, \"when\" TEXT, \"long\" TEXT, \"code\" TEXT, \"big\" ANY) STRICT", schema().single())
        assertEquals(
            listOf(
                listOf<Any?>(1, "00123", 1.5, "2024-01-31", "12345678901234567890", "1", 9007199254740993),
                listOf<Any?>(2, "10115", 2.0, null, "1", "x", 0.5),
            ),
            database.query("SELECT * FROM data"),
        )
    }

    @Test
    fun `a mixed column keeps each value's own type and what has no value is counted`() {
        val rows = "<row><c t=\"str\"><v>m</v></c><c t=\"str\"><v>b</v></c><c t=\"str\"><v>e</v></c></row>" +
            "<row><c><v>1</v></c><c t=\"b\"><v>1</v></c><c t=\"e\"><v>#N/A</v></c></row>" +
            "<row><c t=\"str\"><v>01</v></c><c t=\"b\"><v>0</v></c><c><f>A1</f></c></row><row><c t=\"b\"><v>1</v></c><c r=\"C4\"><v>4</v></c></row>"

        val import = import(directory.zip("m.xlsx", parts(rows))).single()

        assertEquals(2, import.cellsWithoutValue)
        assertEquals(
            listOf(listOf<Any?>("integer", 1, 1, null), listOf<Any?>("text", "01", 0, null), listOf<Any?>("text", "true", null, 4)),
            database.query("SELECT typeof(m), * FROM S"),
        )
    }

    @Test
    fun `a hostile, missing or repeated name becomes a safe one and is reported`() {
        val hostile = "a\" TEXT); DROP TABLE other; --"
        val long = "x".repeat(80)
        val headers = listOf(hostile, "'; DELETE FROM data; '", "", "Total", "total", "TOTAL ", "2024", "\u0000", "größe (cm)", long, "sqlite_x", "select", "-- ;")
        val file = directory.workbook {
            sheet("x\"; DROP TABLE y", headers.map { it.ifEmpty { null } }.map { if (it == "\u0000") " " else it }, List(headers.size) { 1 })
            sheet("sqlite_master", listOf("a"), listOf(1))
            sheet("X_ DROP TABLE y", listOf("a"), listOf(1))
        }

        val imports = import(file)

        assertEquals(listOf("x_DROP_TABLE_y", "_sqlite_master", "X_DROP_TABLE_y_2"), imports.map { it.table })
        assertEquals(
            listOf(
                hostile to "a_TEXT_DROP_TABLE_other", "'; DELETE FROM data; '" to "DELETE_FROM_data", "" to "column_3", "total" to "total_2", "TOTAL" to "TOTAL_3",
                "2024" to "_2024", "" to "column_8", "größe (cm)" to "größe_cm", long to "x".repeat(63), "sqlite_x" to "_sqlite_x", "-- ;" to "column_13",
            ),
            imports.first().renamed,
        )
        assertEquals(3, schema().size)
        assertEquals(listOf(listOf<Any?>(1, 1)), database.query("SELECT \"select\", TOTAL_3 FROM x_DROP_TABLE_y"))
    }

    @Test
    fun `values that look like SQL are stored as they are`() {
        val value = "x'); DROP TABLE data; --"

        import(directory.text("v.csv", "a\n$value\n"))

        assertEquals(listOf(listOf<Any?>(value)), database.query("SELECT a FROM data"))
    }

    @Test
    fun `a second import is refused and replace writes a whole new database`() {
        import(directory.text("a.csv", "n\n1\n2\n"))
        val before = Files.readAllBytes(database).toList()

        val refused = refusal { import(directory.text("a.csv", "n\n1\n2\n")) }

        assertEquals("KAIT-E234", refused.code)
        assertContains(refused.message.orEmpty(), "Pass replace = true")
        assertEquals(before, Files.readAllBytes(database).toList())
        assertEquals(1, import(directory.text("b.csv", "m\n7\n"), replace = true).single().rows)
        assertEquals(listOf(listOf<Any?>(7)), database.query("SELECT * FROM data"))
        assertEquals(1, schema().size)
    }

    @Test
    fun `of two imports to one new target at the same time one is done and the other refused`() = runBlocking<Unit> {
        val uploads = listOf(1, 2).map { value -> value to SheetFile.open(directory.text("$value.csv", "n\n" + "$value\n".repeat(200))) }
        repeat(100) { round ->
            val target = directory.resolve("round$round.db")

            val outcomes = uploads.map { (value, upload) -> async(Dispatchers.IO) { value to runCatching { upload.importTo(target) } } }.awaitAll()

            val done = outcomes.filter { (_, outcome) -> outcome.isSuccess }.map { (value, _) -> value }
            assertEquals(1, done.size, "round $round: $outcomes")
            val refused = outcomes.firstNotNullOf { (_, outcome) -> outcome.exceptionOrNull() }
            assertContains(refused.message.orEmpty(), "KAIT-E234: The database was not written: there is a file at its path already")
            assertEquals(listOf(listOf<Any?>(200, done.single(), done.single())), target.query("SELECT count(*), min(n), max(n) FROM data"))
        }
        assertFalse(directory.names().any { it.startsWith(".kait-import-") })
    }

    @Test
    fun `a file system without hard links gets the database by a move`() {
        val file = directory.text("a.csv", "a\n1\n")
        val budget = Budget(Limits(1_000, 1_000, 100), 1.minutes, EmptyCoroutineContext)
        val withoutLinks = listOf(UnsupportedOperationException(), FileSystemException("out.db", null, "Operation not permitted"))
        withoutLinks.forEachIndexed { position, answer ->
            val target = directory.resolve("out$position.db")

            SqliteImport(target, false, budget, link = { _, _ -> throw answer }).run(file, CsvFile(file, budget))

            assertEquals(listOf(listOf<Any?>(1)), target.query("SELECT a FROM data"))
        }
        assertEquals(listOf("a.csv", "out0.db", "out1.db"), directory.names())
    }

    @Test
    fun `a failed import leaves no file, or the old one as it was`() {
        val late = directory.text("late.csv", "a,b\n" + "1,2\n".repeat(20_000) + "1,\"open\n")
        assertEquals("KAIT-E232", refusal { import(late) }.code)
        assertEquals(listOf("late.csv"), directory.names())

        import(directory.text("good.csv", "n\n1\n"))
        val before = Files.readAllBytes(database).toList()
        assertEquals("KAIT-E232", refusal { import(late, replace = true) }.code)
        val rows = directory.text("rows.csv", "a\n" + "1\n".repeat(30))
        assertEquals("KAIT-E233", refusal { runBlocking { SheetFile.open(rows, maxRows = 29).importTo(database, replace = true) } }.code)
        assertContains(refusal { import(directory.text("none.csv", "\n\n"), replace = true) }.message.orEmpty(), "holds no value in any sheet")
        assertEquals(before, Files.readAllBytes(database).toList())
        assertEquals(listOf("good.csv", "late.csv", "none.csv", "out.db", "rows.csv"), directory.names())
    }

    @Test
    fun `a file at the limit on its unpacked size is imported, though each sheet is read twice`() {
        val file = directory.zip("book.xlsx", parts("<row><c><v>1</v></c></row>".repeat(2_000)))
        val unpacked = ZipFile(file.toFile()).use { zip -> zip.entries().asSequence().sumOf { it.size } }

        runBlocking { SheetFile.open(file, maxUnpackedBytes = unpacked).importTo(database) }

        assertEquals(listOf<Any?>(1_999), database.query("SELECT count(*) FROM S").single())
        val tooLarge = refusal { runBlocking { SheetFile.open(file, maxUnpackedBytes = unpacked / 2).importTo(database, replace = true) } }
        assertContains(tooLarge.message.orEmpty(), "unpacks to more than ${unpacked / 2} bytes")

        // An empty sheet is read once, so it counts: here three sheets are one part.
        val sheets = "<sheets>${(1..3).joinToString("") { "<sheet name=\"s$it\" r:id=\"r1\"/>" }}</sheets>"
        val empty = directory.zip("empty.xlsx", parts("<row></row>".repeat(2_000), workbook = sheets))
        assertEquals("KAIT-E233", refusal { runBlocking { SheetFile.open(empty, maxUnpackedBytes = 40_000).importTo(database, replace = true) } }.code)
    }

    @Test
    fun `an import over its time or cancelled leaves no file`() = runBlocking {
        val random = Random(4)
        val large = SheetFile.open(directory.text("large.csv", "a,b\n" + (1..1_000_000).joinToString("\n") { "${random.nextInt()},$it" }))

        val refused = assertFailsWith<KaitConfigurationException> { large.importTo(database, timeout = 500.milliseconds) }
        assertEquals("KAIT-E233", refused.code)
        assertEquals(listOf("large.csv"), directory.names())

        val run = launch(Dispatchers.Default) { large.importTo(database, timeout = 1.minutes) }
        while (directory.names().size == 1) delay(5)
        run.cancelAndJoin()
        assertTrue(run.isCancelled)
        assertEquals(listOf("large.csv"), directory.names())
    }

    @Test
    fun `an upload that changes during the import fails it`() {
        val file = directory.text("a.csv", "a\n1\n2\n")
        val limits = Limits(1_000, 1_000, 100)
        val budget = Budget(limits, 1.minutes, EmptyCoroutineContext)
        val source = object : SheetSource by CsvFile(file, budget) {
            var reads = 0
            override fun rows(sheet: Sheet, onRow: (List<Cell?>) -> Boolean) {
                if (++reads == 2) Files.writeString(file, "a\n1\n")
                CsvFile(file, budget).rows(sheet, onRow)
            }
        }

        assertContains(refusal { SqliteImport(database, false, budget).run(file, source) }.message.orEmpty(), "KAIT-E234: The database was not written: the uploaded file changed")
        assertFalse(database.exists())
    }

    @Test
    fun `an upload that is gone or may not be read is refused without its path`() {
        val file = directory.text("a.csv", "a\n1\n")
        val opened = SheetFile.open(file)
        Files.delete(file)
        assertEquals("KAIT-E234", refusal { runBlocking { opened.importTo(database) } }.code)
        assertEquals(emptyList(), directory.names())

        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val locked = Files.setPosixFilePermissions(directory.text("b.csv", "a\n1\n"), emptySet())
        assumeFalse(Files.isReadable(locked), "The superuser reads every file.")
        assertEquals("KAIT-E231", refusal { SheetFile.open(locked) }.code)
    }

    @Test
    fun `a disk that fails before the move is an import not done`() {
        val file = directory.text("a.csv", "a\n1\n")
        val budget = Budget(Limits(1_000, 1_000, 100), 1.minutes, EmptyCoroutineContext)
        val lost = { directory.toFile().listFiles()!!.single { it.name.startsWith(".kait-import-") }.delete(); Unit }

        val refused = refusal { SqliteImport(database, false, budget, beforeCommit = lost).run(file, CsvFile(file, budget)) }

        assertEquals("KAIT-E234", refused.code)
        assertEquals(listOf("a.csv"), directory.names())
    }

    @Test
    fun `a target that would lose or break something is refused`() {
        val file = directory.text("a.csv", "a\n1\n")
        val opened = SheetFile.open(file)
        fun refusal(target: Path) = refusal { runBlocking { opened.importTo(target, replace = true) } }

        assertEquals("KAIT-E231", refusal(directory).code)
        assertEquals("KAIT-E231", refusal(directory.resolve("missing/x.db")).code)
        assertEquals("KAIT-E231", refusal(directory.resolve("x?mode=ro.db")).code)
        assertContains(refusal(file).message.orEmpty(), "its path is the uploaded file itself")
        for (journal in listOf("-journal", "-wal", "-shm")) {
            val beside = directory.text("out.db$journal", "")
            assertContains(refusal(database).message.orEmpty(), "another connection has the old database open")
            Files.delete(beside)
        }
        assertEquals(listOf("a.csv"), directory.names())
    }

    @Test
    fun `an application without the driver is told to add it`() {
        val withoutDriver = System.getProperty("java.class.path").split(File.pathSeparator).filterNot { "sqlite-jdbc" in it }.map { File(it).toURI().toURL() }
        val upload = directory.text("a.csv", "a\n1\n")
        URLClassLoader(withoutDriver.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            val probe = loader.loadClass("dev.ryvn.kait.tools.sheets.WithoutDriver").getMethod("message", Path::class.java, Path::class.java)

            val message = probe.invoke(null, upload, database) as String

            assertContains(message, "KAIT-E231")
            assertContains(message, "org.xerial:sqlite-jdbc")
        }
        assertEquals(listOf("a.csv"), directory.names())
    }
}

/** Runs in a class loader that has no SQLite driver. */
internal object WithoutDriver {
    @JvmStatic
    fun message(upload: Path, database: Path): String = runBlocking {
        assertFailsWith<KaitConfigurationException> { SheetFile.open(upload).importTo(database) }.message.orEmpty()
    }
}
