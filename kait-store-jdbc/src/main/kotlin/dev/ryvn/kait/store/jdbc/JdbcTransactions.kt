package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.Collections
import java.util.IdentityHashMap
import javax.sql.DataSource
import kotlin.random.Random

/** Tries a store transaction gets in all when the database aborts it because of another transaction. */
internal const val CONTENTION_ATTEMPTS: Int = 5

private const val FIRST_CONTENTION_WAIT_MILLIS = 50L

/**
 * The wait before the try after contention abort [attempt], 1 for the first: a window of 50 ms that doubles with each
 * abort, 400 ms for the last wait, sampled uniformly from its upper half, so transactions that aborted each other do
 * not meet again.
 */
internal fun contentionDelayMillis(attempt: Int, random: Random = Random.Default): Long {
    val window = FIRST_CONTENTION_WAIT_MILLIS shl (attempt - 1)
    return window / 2 + random.nextLong(window / 2 + 1)
}

private val log = LoggerFactory.getLogger(JdbcTransactions::class.java)

/**
 * Version of the execution tables written to the schema marker table by this release. 2: a durable step's intent
 * holds its `boundTo` hash. 3: an approval row records the run version that requested it, the order callAfterApproval
 * reads a step's approvals in. 4: an approval row has its reference, changed arguments, tenant, principal and expiry
 * in columns. 5: a run lease table holds one row per run id, and a step records the lease it was started under.
 * 6: three run record tables hold each run's head, events and aliases. 7: a step has its tool, idempotency key and
 * outcome in columns, a record head the format of its events, and the marker table a second row, the oldest version
 * whose code may use the tables ([EXECUTION_READS_VERSION]). Version 3 to 6 tables are migrated by `migrateSchema`;
 * tables of an earlier version are refused with KAIT-E217, not migrated.
 */
internal const val EXECUTION_SCHEMA_VERSION: Int = 7

/**
 * The oldest version of the execution tables whose code may use the tables this release makes, written beside
 * [EXECUTION_SCHEMA_VERSION]. A later version that only adds to them leaves it where it is, so that processes of this
 * one keep working on them; one that changes what is stored raises it.
 */
internal const val EXECUTION_READS_VERSION: Int = 7

/**
 * Version of the conversation tables written to the schema marker table by this release. 2: a high-water table keeps
 * each conversation's last version, also after its row is deleted. Version 1 tables are migrated by `migrateSchema`.
 */
internal const val CONVERSATION_SCHEMA_VERSION: Int = 2

/**
 * Whether [failure], one of its causes or an exception chained to one of them says that the connection was lost or could
 * not be opened: SQLState class 08, PostgreSQL's 57P01 to 57P05 for a server or session that was ended, or a
 * [SQLTransientConnectionException], as a pool throws when it has no connection to give in time.
 */
internal fun isConnectionLoss(failure: SQLException): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val left = ArrayDeque<Throwable>(listOf(failure))
    while (left.isNotEmpty()) {
        val current = left.removeFirst()
        if (!seen.add(current)) continue
        if (current is SQLTransientConnectionException) return true
        if (current is SQLException) {
            val state = current.sqlState.orEmpty()
            if (state.startsWith("08") || state.startsWith("57P0")) return true
            current.nextException?.let(left::add)
        }
        current.cause?.let(left::add)
    }
    return false
}

/** Whether [failure] says that a table does not exist: PostgreSQL's SQLState 42P01; SQLite has no code for it, only its text. */
@OptIn(ExperimentalKaitApi::class)
internal fun isMissingTable(failure: SQLException, dialect: JdbcDialect): Boolean =
    generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().any { cause ->
        when (dialect) {
            JdbcDialect.PostgreSql -> cause.sqlState == "42P01"
            JdbcDialect.Sqlite -> "no such table" in cause.message.orEmpty()
        }
    }

/**
 * Runs store transactions on [dataSource]. A transaction that the database aborts because of another transaction
 * (PostgreSQL 40001 or 40P01, SQLite BUSY or LOCKED) is rolled back, its connection given back, and run again after
 * [contentionDelayMillis], at most [CONTENTION_ATTEMPTS] times in all. What runs inside is store SQL only, but for the
 * block of [transactionStep], which is made to run again.
 */
@OptIn(ExperimentalKaitApi::class)
internal class JdbcTransactions(private val dataSource: DataSource, private val dialect: JdbcDialect) {

    fun isContention(failure: SQLException): Boolean =
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().any { cause ->
            when (dialect) {
                JdbcDialect.PostgreSql -> cause.sqlState == "40001" || cause.sqlState == "40P01"
                JdbcDialect.Sqlite -> (cause.errorCode and 0xFF) == SQLITE_BUSY || (cause.errorCode and 0xFF) == SQLITE_LOCKED
            }
        }

    /**
     * Runs [block] in one transaction, again after a contention abort; when every try was aborted, [contended] turns
     * the last abort into the store's own conflict. Any other failure of the database, a connection that was lost say,
     * is not tried again here: [failed] turns it into the store's own exception, as it does the last abort when there
     * is no [contended]. The driver's exception is thrown when there is no [failed] either.
     *
     * [waitsForWriters] is for a transaction that computes a row from the row's own latest value, a counter added to.
     * PostgreSQL under repeatable read or serializable aborts it when another transaction changed the row first (at
     * the `INSERT ... ON CONFLICT DO NOTHING` already), and many writers of one row then abort each other past any
     * number of tries; under read committed each statement waits for the other writer and works on the row it left.
     * Such a transaction runs at read committed whatever the session's level is, so each of its statements sees what
     * was committed when it began: a row it reads and then relies on must be locked by it, or guarded by one that is.
     */
    suspend fun <T> run(
        consistentRead: Boolean = false,
        waitsForWriters: Boolean = false,
        contended: ((SQLException) -> Nothing)? = null,
        failed: ((SQLException) -> Nothing)? = null,
        block: (Connection) -> T,
    ): T {
        var attempt = 1
        while (true) {
            val wait = try {
                return once(consistentRead, waitsForWriters, block)
            } catch (failure: SQLException) {
                if (!isContention(failure)) {
                    if (failed != null) failed(failure)
                    throw failure
                }
                val again = if (attempt < CONTENTION_ATTEMPTS) contentionDelayMillis(attempt) else null
                logContention(failure, attempt, again)
                if (again == null) {
                    if (contended != null) contended(failure)
                    if (failed != null) failed(failure)
                    throw failure
                }
                again
            }
            delay(wait)
            attempt++
        }
    }

    private fun logContention(failure: SQLException, attempt: Int, delayMillis: Long?) {
        val event = log.atWarn()
            .addKeyValue("dialect", dialect)
            .addKeyValue("sqlState", failure.sqlState)
            .addKeyValue("attempt", attempt)
            .addKeyValue("exhausted", delayMillis == null)
            .setCause(failure)
        if (delayMillis != null) event.addKeyValue("delayMillis", delayMillis)
        event.log("The database aborted a store transaction because of another transaction")
    }

    /** Runs [read] on a connection of its own in auto-commit mode; null when it fails, with the failure added to [failure]. */
    fun <T> readAfter(failure: SQLException, read: (Connection) -> T): T? =
        try {
            dataSource.connection.use(read)
        } catch (readFailure: SQLException) {
            failure.addSuppressed(readFailure)
            null
        }

    /** Runs [read] on a connection of its own in auto-commit mode; null when that fails. */
    fun <T> readOnOwn(read: (Connection) -> T): T? =
        try {
            dataSource.connection.use(read)
        } catch (_: SQLException) {
            null
        }

    /**
     * On SQLite, starts the transaction again with the write lock, taken by an update of [markerTable] that changes no
     * row; does nothing on PostgreSQL. Call it first in a transaction that reads and then writes: SQLite refuses the
     * lock at once, without the busy timeout, to a transaction that has read. Without the table it takes no lock, and
     * creating the table is the first write.
     */
    fun lockForWriting(connection: Connection, markerTable: String) {
        if (dialect != JdbcDialect.Sqlite) return
        val exists = tableExists(connection, markerTable)
        connection.rollback()
        if (exists) connection.createStatement().use { it.execute("UPDATE $markerTable SET version = version WHERE 1 = 0") }
    }

    /**
     * Checks inside a createSchema transaction that each table of [columns] has the columns this module writes;
     * anything else throws KAIT-E217 and the transaction rolls back, so nothing is created. [checkMarker] checks the
     * recorded schema version after it.
     */
    fun checkTables(connection: Connection, columns: Map<String, List<String>>) {
        columns.forEach { (table, names) ->
            try {
                connection.createStatement().use { it.executeQuery("SELECT ${names.joinToString()} FROM $table WHERE 1 = 0").close() }
            } catch (failure: SQLException) {
                if (isContention(failure)) throw failure
                throw KaitConfigurationException(
                    "KAIT-E217",
                    "Table $table does not have the columns this version of kait-store-jdbc reads and writes " +
                        "(${names.joinToString()}); the database said: ${failure.message}. It was made by another " +
                        "version or by hand, and nothing was created. Change it to the statements in store.schema, " +
                        "or pass another table name or prefix so that new tables are created.",
                    failure,
                )
            }
        }
    }

    /**
     * Checks that [markerTable] holds [version] for [component]; anything else throws KAIT-E217, which names the
     * call of [migrations] that moves the recorded version to [version] when there is one.
     */
    fun checkMarker(
        connection: Connection,
        markerTable: String,
        component: String,
        version: Int,
        tables: String,
        migrations: Map<Int, String> = emptyMap(),
    ) {
        val recorded = recordedVersion(connection, markerTable, component)
        if (recorded != version.toLong()) throw markerRefused(markerTable, recorded, version, tables, migrations)
    }

    /** [checkMarker] for tables that may have no marker yet: only a recorded version other than [version] throws. */
    fun checkRecordedMarker(
        connection: Connection,
        markerTable: String,
        component: String,
        version: Int,
        tables: String,
        migrations: Map<Int, String> = emptyMap(),
    ) {
        val recorded = recordedVersion(connection, markerTable, component) ?: return
        if (recorded != version.toLong()) throw markerRefused(markerTable, recorded, version, tables, migrations)
    }

    /** Whether [table] exists, asked under a savepoint so that a missing table leaves the transaction usable. */
    fun tableExists(connection: Connection, table: String): Boolean {
        val savepoint = connection.setSavepoint()
        try {
            connection.createStatement().use { it.executeQuery("SELECT 1 FROM $table WHERE 1 = 0").close() }
        } catch (failure: SQLException) {
            if (isContention(failure)) throw failure
            connection.rollback(savepoint)
            return false
        }
        connection.releaseSavepoint(savepoint)
        return true
    }

    /** The version [markerTable] records for [component], or null when it has no row for it. */
    fun recordedVersion(connection: Connection, markerTable: String, component: String): Long? =
        connection.prepareStatement("SELECT version FROM $markerTable WHERE name = ?").use { statement ->
            statement.setString(1, component)
            statement.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
        }

    fun markerRefused(
        markerTable: String,
        recorded: Long?,
        version: Int,
        tables: String,
        migrations: Map<Int, String>,
    ): KaitConfigurationException {
        val migration = recorded?.let { migrations[it.toInt()] }
        val fix = if (migration != null) {
            "Call $migration once, from one process, to move them to schema version $version, then start again."
        } else {
            "This alpha does not migrate tables of this schema version. Use the kait-store-jdbc version that wrote " +
                "these tables, or pass another table name or prefix so that new tables are created."
        }
        return KaitConfigurationException(
            "KAIT-E217",
            "Table $markerTable records schema version $recorded for $tables; this version of kait-store-jdbc " +
                "reads and writes schema version $version, and nothing was changed. $fix",
        )
    }

    private fun <T> once(consistentRead: Boolean, waitsForWriters: Boolean, block: (Connection) -> T): T =
        dataSource.connection.use { connection ->
            require(!(consistentRead && waitsForWriters)) { "A transaction cannot ask for both levels." }
            val autoCommit = connection.autoCommit
            val isolation = connection.transactionIsolation
            val level = when {
                dialect != JdbcDialect.PostgreSql -> isolation
                consistentRead && isolation < Connection.TRANSACTION_REPEATABLE_READ -> Connection.TRANSACTION_REPEATABLE_READ
                waitsForWriters && isolation > Connection.TRANSACTION_READ_COMMITTED -> Connection.TRANSACTION_READ_COMMITTED
                else -> isolation
            }
            val moved = level != isolation
            if (moved) connection.transactionIsolation = level
            connection.autoCommit = false
            val result = try {
                block(connection).also { connection.commit() }
            } catch (failure: Throwable) {
                try {
                    connection.rollback()
                    connection.autoCommit = autoCommit
                    if (moved) connection.transactionIsolation = isolation
                } catch (cleanupFailure: SQLException) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
            connection.autoCommit = autoCommit
            if (moved) connection.transactionIsolation = isolation
            result
        }

    private companion object {
        const val SQLITE_BUSY = 5
        const val SQLITE_LOCKED = 6
    }
}
