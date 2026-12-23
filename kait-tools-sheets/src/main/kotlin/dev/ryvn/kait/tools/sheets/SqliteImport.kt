@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.sqlite.SQLiteConfig
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException

/**
 * Writes a new database beside [database] and moves it into place when it is complete. One transaction in the final
 * file would hide the rows from a reader as well, but not from a copy of the file, and it would lock readers out
 * or need files beside the database that a copy misses. A move or a new link within a directory is one step for both.
 */
internal class SqliteImport(
    private val database: Path,
    private val replace: Boolean,
    private val budget: Budget,
    private val beforeCommit: () -> Unit = {},
    private val link: (Path, Path) -> Unit = { name, existing -> Files.createLink(name, existing) },
) {
    fun run(upload: Path, source: SheetSource): List<SheetImport> {
        requireTarget(upload)
        var temporary: Path? = null
        try {
            val file = Files.createTempFile(database.parent, ".kait-import-", ".tmp").also { temporary = it }
            val imports = damageAsRefusal { write(file, source) }
            FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }
            budget.check()
            requireTarget(upload)
            place(file)
            return imports
        } catch (e: SQLException) {
            throw notImported("SQLite could not write it", "The cause says what SQLite answered; try again when it is fixed.", e)
        } catch (e: IOException) {
            throw diskFailed(e)
        } catch (e: LinkageError) {
            throw KaitConfigurationException(
                WRONG_SETUP,
                "The SQLite driver is missing or too old, so no database was written. Add org.xerial:sqlite-jdbc to the application.",
                e,
            )
        } finally {
            try {
                temporary?.let(Files::deleteIfExists)
            } catch (_: IOException) {
                // The import is done or has failed already; a temporary file that stays must not change which.
            }
        }
    }

    /** A move replaces whatever is there by now; a link is made only when nothing is, so one of two imports is refused. */
    private fun place(file: Path) {
        if (!replace) {
            try {
                return link(database, file)
            } catch (e: FileAlreadyExistsException) {
                throw targetExists(e)
            } catch (_: UnsupportedOperationException) {
                // No hard links here: move it.
            } catch (_: IOException) {
                // Nor here, as some file systems say it. When it was the disk, the move fails too and says so.
            }
        }
        Files.move(file, database, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun requireTarget(upload: Path) {
        val directory = database.parent
        if (directory == null || !Files.isDirectory(directory) || Files.isDirectory(database) || '?' in database.toString()) {
            throw KaitConfigurationException(
                WRONG_SETUP,
                "The path given to SheetFile.importTo is no file name in a directory that exists, or it holds a '?', where the SQLite " +
                    "driver ends a file name, so no database was written. Create the directory first and pass a path in it.",
            )
        }
        if (Files.exists(database)) {
            if (!replace) throw targetExists()
            if (Files.isSameFile(database, upload)) throw notImported("its path is the uploaded file itself", "Pass another path.")
        }
        // SQLite would apply a journal left by the old database to the new one.
        if (JOURNALS.any { Files.exists(database.resolveSibling("${database.fileName}$it")) }) {
            throw notImported(
                "a -journal, -wal or -shm file beside its path says that another connection has the old database open to write, or crashed",
                "Close every connection that writes it, or pass another path.",
            )
        }
    }

    private fun write(file: Path, source: SheetSource): List<SheetImport> {
        // Nobody else sees the file, and a failure deletes it: no journal is needed, and it is forced to disk once at the end.
        val config = SQLiteConfig().apply {
            setJournalMode(SQLiteConfig.JournalMode.OFF)
            setSynchronous(SQLiteConfig.SynchronousMode.OFF)
        }
        return config.createConnection("jdbc:sqlite:$file").use { connection ->
            connection.autoCommit = false
            val tables = mutableSetOf<String>()
            val imports = source.sheets.mapNotNull { sheet ->
                Survey.of(source, sheet, budget)?.let { table(connection, source, sheet, it, unusedName(sqlName(sheet.name, "sheet"), tables)) }
            }
            if (imports.isEmpty()) throw unreadable("it holds no value in any sheet", "Upload a file with a header row and rows.")
            beforeCommit()
            connection.commit()
            imports
        }
    }

    private fun table(connection: Connection, source: SheetSource, sheet: Sheet, survey: Survey, table: String): SheetImport {
        val used = mutableSetOf<String>()
        val names = survey.names.mapIndexed { position, name -> unusedName(sqlName(name, "column_${position + 1}"), used) }
        val types = survey.columns.map { it.type }
        connection.createStatement().use { statement ->
            statement.execute(
                names.zip(types).joinToString(", ", "CREATE TABLE ${quoted(table)} (", ") STRICT") { (name, type) -> "${quoted(name)} ${type.sql}" },
            )
        }
        var rows = 0L
        var withoutValue = 0L
        connection.prepareStatement(names.joinToString(", ", "INSERT INTO ${quoted(table)} VALUES (", ")") { "?" }).use { insert ->
            source.table(sheet) { row ->
                if (row.size > types.size) throw changed()
                types.forEachIndexed { position, type ->
                    val cell = row.getOrNull(position)
                    if (cell != null && !cell.isValue) withoutValue++
                    insert.set(position + 1, cell?.takeIf { it.isValue }, type, source.typed)
                }
                insert.executeUpdate()
                rows++
                true
            }
        }
        if (rows != survey.rows) throw changed()
        val renamed = names.mapIndexed { position, name -> survey.header.written(position) to name }.filter { (written, name) -> written != name }
        return SheetImport(sheet.name, table, rows, renamed, withoutValue)
    }

    private fun PreparedStatement.set(at: Int, cell: Cell?, type: Column.Type, typed: Boolean) {
        if (cell == null) return setObject(at, null)
        val judged = if (typed || type == Column.Type.Text) cell else Cell.numberIn(cell.toString()) ?: cell
        when (val value = judged.value) {
            is Long -> if (type == Column.Type.Decimal) setDouble(at, value.toDouble()) else setLong(at, value)
            is Double -> setDouble(at, value)
            is Boolean -> if (type == Column.Type.Boolean) setLong(at, if (value) 1 else 0) else setString(at, value.toString())
            else -> setString(at, value.toString())
        }
    }

    private fun targetExists(cause: Exception? = null) =
        notImported("there is a file at its path already", "Pass replace = true to replace it, or another path.", cause)

    private fun changed() = notImported("the uploaded file changed while it was read", "Import it again.")

    private companion object {
        val JOURNALS = listOf("-journal", "-wal", "-shm")
    }
}

private fun notImported(problem: String, fix: String, cause: Exception? = null) =
    KaitConfigurationException(NOT_IMPORTED, "The database was not written: $problem. $fix", cause)

internal fun diskFailed(cause: IOException) =
    notImported("a file could not be read, written or moved into place", "The cause says which; try again when it is fixed.", cause)

private const val MAX_SQL_NAME = 63
private val NOT_IN_A_NAME = Regex("[^\\p{L}\\p{M}\\p{N}]+")

/** [text] as a name of letters, digits and `_` only; [otherwise] when nothing is left of it. */
internal fun sqlName(text: String, otherwise: String): String {
    val name = text.replace(NOT_IN_A_NAME, "_").trim('_').safeTake(MAX_SQL_NAME).ifEmpty { otherwise }
    return if (name.first().isDigit() || name.startsWith("sqlite_", ignoreCase = true)) "_$name" else name
}

private fun quoted(name: String): String = "\"${name.replace("\"", "\"\"")}\""
