package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Tries a store transaction gets in all when the database aborts it because of another transaction. */
internal const val CONTENTION_ATTEMPTS: Int = 3

private val log = LoggerFactory.getLogger(JdbcTransactions::class.java)

/**
 * Version of the execution tables written to the schema marker table by this release. 2: a durable step's intent
 * holds its `boundTo` hash. 3: an approval row records the run version that requested it, the order callAfterApproval
 * reads a step's approvals in. 4: an approval row has its reference, changed arguments, tenant, principal and expiry
 * in columns. 5: a run lease table holds one row per run id, and a step records the lease it was started under.
 * 6: three run record tables hold each run's head, events and aliases. Version 3, 4 and 5 tables are migrated by
 * `migrateSchema`; tables of an earlier version are refused with KAIT-E217, not migrated.
 */
internal const val EXECUTION_SCHEMA_VERSION: Int = 6

/**
 * Version of the conversation tables written to the schema marker table by this release. 2: a high-water table keeps
 * each conversation's last version, also after its row is deleted. Version 1 tables are migrated by `migrateSchema`.
 */
internal const val CONVERSATION_SCHEMA_VERSION: Int = 2

/**
 * Runs store transactions on [dataSource]. A transaction that the database aborts because of another transaction
 * (PostgreSQL 40001 or 40P01, SQLite BUSY or LOCKED) is rolled back and run again, store SQL only, at most
 * [CONTENTION_ATTEMPTS] times in all; the caller's own code never runs inside.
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
     * the last abort into the store's own conflict, or the driver's exception is thrown when there is none.
     */
    fun <T> run(
        consistentRead: Boolean = false,
        contended: ((SQLException) -> Nothing)? = null,
        block: (Connection) -> T,
    ): T {
        var attempt = 1
        while (true) {
            try {
                return once(consistentRead, block)
            } catch (failure: SQLException) {
                if (!isContention(failure)) throw failure
                logContention(failure, attempt)
                if (attempt == CONTENTION_ATTEMPTS) {
                    if (contended != null) contended(failure)
                    throw failure
                }
                attempt++
            }
        }
    }

    private fun logContention(failure: SQLException, attempt: Int) {
        log.atWarn()
            .addKeyValue("dialect", dialect)
            .addKeyValue("sqlState", failure.sqlState)
            .addKeyValue("attempt", attempt)
            .addKeyValue("exhausted", attempt == CONTENTION_ATTEMPTS)
            .setCause(failure)
            .log("The database aborted a store transaction because of another transaction")
    }

    /** Runs [read] on a connection of its own in auto-commit mode; null when it fails, with the failure added to [failure]. */
    fun <T> readAfter(failure: SQLException, read: (Connection) -> T): T? =
        try {
            dataSource.connection.use(read)
        } catch (readFailure: SQLException) {
            failure.addSuppressed(readFailure)
            null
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

    private fun markerRefused(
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

    private fun <T> once(consistentRead: Boolean, block: (Connection) -> T): T =
        dataSource.connection.use { connection ->
            val autoCommit = connection.autoCommit
            val isolation = connection.transactionIsolation
            val raise = consistentRead && dialect == JdbcDialect.PostgreSql &&
                isolation < Connection.TRANSACTION_REPEATABLE_READ
            if (raise) connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.autoCommit = false
            val result = try {
                block(connection).also { connection.commit() }
            } catch (failure: Throwable) {
                try {
                    connection.rollback()
                    connection.autoCommit = autoCommit
                    if (raise) connection.transactionIsolation = isolation
                } catch (cleanupFailure: SQLException) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
            connection.autoCommit = autoCommit
            if (raise) connection.transactionIsolation = isolation
            result
        }

    private companion object {
        const val SQLITE_BUSY = 5
        const val SQLITE_LOCKED = 6
    }
}
