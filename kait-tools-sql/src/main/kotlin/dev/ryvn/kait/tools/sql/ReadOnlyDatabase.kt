@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Duration

/**
 * Experimental: a database that [sqlTools] can read and cannot write. Kait opens it itself and never takes a connection
 * or a `DataSource`, because it could not know what those allow. It holds no open connection, so there is nothing to
 * close and one instance serves any number of runs.
 *
 * It says which file may be read, not which rows: whoever may use this database may read every table in it. To keep
 * users apart, give each their own file, or views and tables that hold only their rows.
 */
@ExperimentalKaitApi
public sealed class ReadOnlyDatabase {
    /** A new connection that cannot write, for one tool call; [busyTimeout] is how long it waits for a writer's lock. */
    internal abstract fun connect(busyTimeout: Duration): Connection

    /** The model's [text] as the one statement to run, which can only be a SELECT; else [RefusedQuery]. */
    internal abstract fun select(text: String): String

    /** What [error] says about the model's [text], or null when it is not the model's to repair or to read. */
    internal abstract fun explain(error: SQLException, text: String): String?

    /** Rows of `[name, kind]`, one per table and view, in a fixed order. */
    internal abstract val tables: String

    /** Rows of `[name, declared type, notes]`, one per column of the table bound as the only parameter. */
    internal abstract val columns: String

    /** [name] as a quoted name in a statement. */
    internal abstract fun quoted(name: String): String

    /** Opens databases for [sqlTools]. */
    public companion object {
        /**
         * Experimental: the SQLite database in [file], which must exist. Add `org.xerial:sqlite-jdbc` to your
         * application; Kait brings no driver.
         *
         * Every connection is opened read-only by SQLite's open mode, with `query_only` on, no second file
         * (`ATTACH` and `VACUUM INTO` fail) and no extension loading. Before a connection is used, Kait tries a write
         * and an `ATTACH` on it. This call does the same once, so it blocks for a few milliseconds.
         *
         * Throws [KaitConfigurationException] (KAIT-E230) when the driver is missing, there is no such file, it is
         * not a SQLite database, its path holds a `?` (the driver would open another file), or the connection could
         * still write. No message names the path. SQLite may create its own `-wal` and `-shm` files beside a database
         * in WAL mode; it changes no data.
         */
        @ExperimentalKaitApi
        public fun sqlite(file: Path): ReadOnlyDatabase = SqliteDatabase.open(file)
    }
}

/** A text that is not run; [message] is written for the model. */
internal class RefusedQuery(message: String) : Exception(message)

internal fun notReadOnly(problem: String, fix: String, cause: Throwable? = null): KaitConfigurationException =
    KaitConfigurationException("KAIT-E230", "$problem, so no SQL tool can read it and nothing was run. $fix", cause)
