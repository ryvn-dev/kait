package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Tries a store transaction gets in all when the database aborts it because of another transaction. */
internal const val CONTENTION_ATTEMPTS: Int = 3

/**
 * Version of the execution tables written to the schema marker table by this release. 2: a durable step's intent
 * holds its `boundTo` hash. 3: an approval row records the run version that requested it, the order callAfterApproval
 * reads a step's approvals in. Tables of an earlier version are refused with KAIT-E217, not migrated.
 */
internal const val EXECUTION_SCHEMA_VERSION: Int = 3

/** Version of the conversation table written to the schema marker table by this release. */
internal const val CONVERSATION_SCHEMA_VERSION: Int = 1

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
                if (attempt == CONTENTION_ATTEMPTS) {
                    if (contended != null) contended(failure)
                    throw failure
                }
                attempt++
            }
        }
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

    /** Checks that [markerTable] holds [version] for [component]; anything else throws KAIT-E217. */
    fun checkMarker(connection: Connection, markerTable: String, component: String, version: Int, tables: String) {
        val recorded = connection.prepareStatement("SELECT version FROM $markerTable WHERE name = ?").use { statement ->
            statement.setString(1, component)
            statement.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
        }
        if (recorded != version.toLong()) {
            throw KaitConfigurationException(
                "KAIT-E217",
                "Table $markerTable records schema version $recorded for $tables; this version of kait-store-jdbc " +
                    "reads and writes schema version $version, and nothing was changed. This alpha does not migrate " +
                    "tables between schema versions. Use the kait-store-jdbc " +
                    "version that wrote these tables, or pass another table name or prefix so that new tables are created.",
            )
        }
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
