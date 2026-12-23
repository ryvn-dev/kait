@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: a workbook (`.xlsx`, `.xlsm`) or CSV file somebody uploaded, for [sheetTools] to read and for [importTo]
 * to store as a SQLite database. It holds no open file, so there is nothing to close and one instance serves any number
 * of runs.
 *
 * **What is read.** Values only. A formula gives the value the file stores for it and is never calculated; macros,
 * links and embedded files are never opened. The first row with a value is the header; rows without any value are
 * skipped. A date is ISO text (`2024-01-31`, `2024-01-31T10:30:00`), in the file's own date system (1900 or 1904).
 *
 * It says which file may be read, not who may read it: that is your application's rule.
 */
@ExperimentalKaitApi
public class SheetFile private constructor(private val file: Path, private val limits: Limits) {

    /**
     * Experimental: writes every sheet as a table of a new SQLite database at [database], and returns one [SheetImport]
     * for each table. Call it when the file is uploaded, before an agent runs; it is no tool, so no model decides it.
     * Add `org.xerial:sqlite-jdbc` to your application.
     *
     * - **All or nothing.** The database is written under a temporary name in the same directory and moved into place
     *   when it is complete. Who opens or copies [database] at any moment gets the old complete file, or none, or the new
     *   complete one. When this throws, [database] is as it was; when it is cancelled, it is as it was or complete.
     * - **Never twice into one table.** Each call writes a new database. When [database] exists the call is refused,
     *   unless [replace] is true: then the whole file is replaced. Two calls at the same time for one [database] each
     *   write a complete file, and the later one stays.
     * - **Names.** Every run of characters of a sheet or column name that are not letters or digits becomes one `_`; a
     *   leading digit gets a `_` in front, a name is cut to 63 characters, and a second use of a name (whatever its case)
     *   gets `_2`. A column without a header is `column_` and its position. A CSV file's table is `data`.
     * - **Types.** From all rows: `INTEGER`, `REAL`, or `TEXT` (dates too), `INTEGER` 1 and 0 for a column of only
     *   booleans, and `ANY` for a column of several kinds, where each value keeps its own. A CSV column is a number column only when every
     *   value is a number that loses nothing, so `007` or 20 digits keep the column text. Tables are `STRICT`.
     * - A sheet without a value gives no table. An empty cell, an error such as `#N/A` and a formula without a stored
     *   value are NULL; the last two are counted in [SheetImport.cellsWithoutValue].
     *
     * The file can be read only by the user this process runs as. A process that is killed can leave a file named
     * `.kait-import-*.tmp` beside [database]. Blocking work runs on `Dispatchers.IO`.
     *
     * Throws [SheetException]: KAIT-E149 when the content cannot be read, KAIT-E150 when it goes over a limit or
     * [timeout], KAIT-E151 when the database could not be put in place or was there already, and KAIT-E231 when the SQLite
     * driver is missing or a path is wrong. Throws [KaitConfigurationException] KAIT-E216 when [timeout] is not
     * 1 millisecond to 24 hours.
     */
    public suspend fun importTo(database: Path, replace: Boolean = false, timeout: Duration = 1.minutes): List<SheetImport> {
        requireSetting(timeout in TIMEOUTS) { "SheetFile.importTo: timeout must be 1 millisecond to 24 hours, but was $timeout" }
        return withContext(Dispatchers.IO) {
            read(timeout, currentCoroutineContext()) { source, budget ->
                SqliteImport(database.toAbsolutePath(), replace, budget).run(file, source)
            }
        }
    }

    /** Opens the file, runs the blocking [block] on it within [timeout], and closes it. */
    internal fun <T> read(timeout: Duration, context: CoroutineContext, block: (SheetSource, Budget) -> T): T {
        val budget = Budget(limits, timeout, context)
        return damageAsRefusal { openSource(file, limits, budget).use { block(it, budget) } }
    }

    override fun toString(): String = "SheetFile"

    /** Opens uploaded files. */
    public companion object {
        /**
         * Experimental: the workbook or CSV [file]. What it is follows from its content, not from its name. This call
         * reads its first part, so it blocks for a few milliseconds.
         *
         * Refused with KAIT-E149, each with a text that says what to do: `.xls` and password-protected workbooks,
         * `.xlsb`, `.ods`, a text that is not UTF-8 (or UTF-16 with a byte order mark), a damaged file, and XML with a
         * document type. The text names no path, so you can show it to the user.
         *
         * Every call that reads the file is bounded, KAIT-E150 when it goes over: a file of [maxBytes]; [maxUnpackedBytes]
         * of unpacked parts and repeated texts; [maxRows] rows in a sheet; and fixed limits of 2,000 columns, 100,000 characters in
         * a cell, 2,000 parts and 1,000 sheets in a workbook, and parts that unpack to more than 100 times their size.
         * These limits bound what a call reads, not its memory exactly: a workbook near them can need several hundred MB
         * of heap.
         *
         * Throws [SheetException] as above, and with KAIT-E231 when there is no such file. Throws
         * [KaitConfigurationException] KAIT-E216 when a limit is not positive.
         */
        @ExperimentalKaitApi
        public fun open(
            file: Path,
            maxBytes: Long = 50_000_000,
            maxUnpackedBytes: Long = 200_000_000,
            maxRows: Int = 1_000_000,
        ): SheetFile {
            requireSetting(maxBytes > 0 && maxUnpackedBytes > 0 && maxRows > 0) {
                "SheetFile.open: maxBytes, maxUnpackedBytes and maxRows must be positive, " +
                    "but were $maxBytes, $maxUnpackedBytes and $maxRows"
            }
            if (!Files.isRegularFile(file)) {
                throw SheetException(
                    WRONG_SETUP,
                    "The path given to SheetFile.open names no file, so nothing was read. Store the upload first and pass its path.",
                )
            }
            return SheetFile(file.toAbsolutePath(), Limits(maxBytes, maxUnpackedBytes, maxRows)).also { opened ->
                opened.read(OPEN_TIMEOUT, EmptyCoroutineContext) { source, _ -> source.sheets }
            }
        }
    }
}

/** Experimental: one table that [SheetFile.importTo] wrote. */
@ExperimentalKaitApi
public class SheetImport internal constructor(
    /** The sheet's name in the workbook; `data` for a CSV file. */
    public val sheet: String,
    /** The table's name in the database. */
    public val table: String,
    /** How many rows the table has. */
    public val rows: Long,
    /** Each column whose name in the table differs from its header, as header to name; the header is empty when it was missing. */
    public val renamed: List<Pair<String, String>>,
    /** How many cells are NULL because they held an error such as `#N/A`, or a formula whose value the file does not store. */
    public val cellsWithoutValue: Long,
) {
    override fun toString(): String =
        "SheetImport(sheet=$sheet, table=$table, rows=$rows, renamed=$renamed, cellsWithoutValue=$cellsWithoutValue)"
}

/**
 * Experimental: an uploaded file was refused or an import was not done; [code] says which. KAIT-E149: the content is not
 * a workbook or CSV file that can be read. KAIT-E150: it goes over a limit. KAIT-E151: the import wrote no database.
 * KAIT-E231: a path is wrong or the SQLite driver is missing. The message starts with the code and names no path.
 */
@ExperimentalKaitApi
public class SheetException internal constructor(
    /** The stable error code, such as `KAIT-E149`. */
    public val code: String,
    internal val problem: String,
    cause: Throwable? = null,
) : RuntimeException("$code: $problem", cause)

internal const val UNREADABLE = "KAIT-E149"
internal const val OVER_LIMIT = "KAIT-E150"
internal const val NOT_IMPORTED = "KAIT-E151"
internal const val WRONG_SETUP = "KAIT-E231"

internal val TIMEOUTS = 1.milliseconds..24.hours
private val OPEN_TIMEOUT = 10.seconds

internal inline fun requireSetting(valid: Boolean, problem: () -> String) {
    if (!valid) throw KaitConfigurationException("KAIT-E216", "${problem()}. Nothing was read or registered.")
}
