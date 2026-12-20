package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** Tries a store transaction gets in all when the database aborts it because of another transaction. */
internal const val CONTENTION_ATTEMPTS: Int = 3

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
