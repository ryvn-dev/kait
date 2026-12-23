@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection
import org.sqlite.SQLiteLimits
import java.io.File
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class SqliteDatabase(
    private val file: File,
    private val open: (File, Duration) -> Connection = ::openReadOnly,
) : ReadOnlyDatabase() {

    override fun connect(busyTimeout: Duration): Connection {
        val connection = try {
            open(file, busyTimeout)
        } catch (e: LinkageError) {
            throw notReadOnly(
                "The SQLite driver on the class path is missing or too old to open the database read-only",
                "Add org.xerial:sqlite-jdbc to the application, in the version Kait is tested with.",
                e,
            )
        }
        try {
            connection.createStatement().use(::requireNoWrites)
        } catch (e: Throwable) {
            connection.close()
            throw e
        }
        return connection
    }

    override fun select(text: String): String = sqliteSelect(text)

    override fun explain(error: SQLException, text: String): String? {
        val detail = error.message.orEmpty().substringAfter('(', "").removeSuffix(")")
        return when (error.errorCode and PRIMARY_CODE) {
            SQLITE_ERROR, SQLITE_READONLY, SQLITE_MISMATCH -> when {
                detail.isEmpty() -> null
                detail.startsWith(NO_COLUMN) && "\"${detail.removePrefix(NO_COLUMN)}\"" in text ->
                    "$detail. Double quotes hold a name; write a text value in single quotes."
                SYNTAX_PROBLEMS.any { it in detail } ->
                    "$detail. Send one complete SELECT, WITH ... SELECT or VALUES statement; nothing else is run."
                else -> "$detail."
            }
            SQLITE_TOOBIG -> "a value is longer than $MAX_VALUE_BYTES bytes. Leave that column out."
            SQLITE_BUSY, SQLITE_LOCKED -> "another process is writing to the database. Try again."
            else -> null
        }
    }

    override val tables: String =
        "SELECT name, type FROM pragma_table_list WHERE schema = 'main' AND type IN ('table', 'view', 'virtual') " +
            "AND name NOT LIKE 'sqlite!_%' ESCAPE '!' ORDER BY name"

    override val columns: String =
        "SELECT name, type, trim(CASE WHEN pk > 0 THEN 'primary key ' ELSE '' END || " +
            "CASE WHEN [notnull] THEN 'not null ' ELSE '' END || CASE WHEN hidden > 1 THEN 'generated' ELSE '' END) " +
            "FROM pragma_table_xinfo(?) WHERE hidden <> 1 ORDER BY cid"

    override fun quoted(name: String): String = "`${name.replace("`", "``")}`"

    override fun toString(): String = "ReadOnlyDatabase(sqlite)"

    companion object {
        fun open(path: Path): SqliteDatabase {
            val file = path.toFile().absoluteFile
            if ('?' in file.path) {
                throw notReadOnly(
                    "The path given to ReadOnlyDatabase.sqlite holds a '?', where the SQLite driver ends the file name",
                    "Rename the file or its directory.",
                )
            }
            if (!file.isFile) {
                throw notReadOnly(
                    "The path given to ReadOnlyDatabase.sqlite names no file",
                    "Create the database first; when a user has none yet, throw a ToolException that says so instead.",
                )
            }
            val database = SqliteDatabase(file)
            try {
                database.connect(FIRST_BUSY_TIMEOUT).use { connection ->
                    connection.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_schema").close() }
                }
            } catch (e: SQLException) {
                if (e.errorCode and PRIMARY_CODE !in setOf(SQLITE_BUSY, SQLITE_LOCKED)) {
                    throw notReadOnly(
                        "The file given to ReadOnlyDatabase.sqlite could not be read as a SQLite database",
                        "Pass a SQLite database file this process may read; the cause says what SQLite answered.",
                        e,
                    )
                }
            }
            return database
        }
    }
}

/** The longest text or blob a query may read or build, the value SQLite's own advice on untrusted SQL gives. */
internal const val MAX_VALUE_BYTES = 1_000_000

private val FIRST_BUSY_TIMEOUT = 2.seconds

private const val PRIMARY_CODE = 0xFF
private const val SQLITE_ERROR = 1
private const val SQLITE_BUSY = 5
private const val SQLITE_LOCKED = 6
private const val SQLITE_READONLY = 8
private const val SQLITE_TOOBIG = 18
private const val SQLITE_MISMATCH = 20

private const val NO_COLUMN = "no such column: "
private val SYNTAX_PROBLEMS = listOf("syntax error", "incomplete input", "unrecognized token")

private fun openReadOnly(file: File, busyTimeout: Duration): Connection {
    val config = SQLiteConfig().apply {
        setReadOnly(true)
        enableLoadExtension(false)
        setBusyTimeout(busyTimeout.inWholeMilliseconds.toInt())
    }
    val connection = config.createConnection("jdbc:sqlite:${file.path}") as SQLiteConnection
    try {
        connection.setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0)
        connection.setLimit(SQLiteLimits.SQLITE_LIMIT_LENGTH, MAX_VALUE_BYTES)
    } catch (e: Throwable) {
        connection.close()
        throw e
    }
    return connection
}

/** Tries a write, before `query_only` can hide a writable file, and a second file; either one working is KAIT-E230. */
private fun requireNoWrites(statement: Statement) {
    statement.execute("BEGIN")
    try {
        requireRefused(statement, "PRAGMA user_version = 1", SQLITE_READONLY, "a trial write was not refused")
    } finally {
        statement.execute("ROLLBACK")
    }
    requireRefused(statement, "ATTACH ':memory:' AS kait_trial", SQLITE_ERROR, "a second database could be attached")
    statement.execute("PRAGMA query_only = ON")
    statement.execute("PRAGMA trusted_schema = OFF")
}

/** Any other failure than [refusal], such as a writer's lock, shows nothing about writes and goes to the caller. */
private fun requireRefused(statement: Statement, sql: String, refusal: Int, otherwise: String) {
    try {
        statement.execute(sql)
    } catch (e: SQLException) {
        if (e.errorCode and PRIMARY_CODE == refusal) return
        throw e
    }
    throw stillWrites(otherwise)
}

private fun stillWrites(what: String): KaitConfigurationException = notReadOnly(
    "The SQLite database could not be opened read-only ($what)",
    "Use the version of org.xerial:sqlite-jdbc that Kait is tested with.",
)
