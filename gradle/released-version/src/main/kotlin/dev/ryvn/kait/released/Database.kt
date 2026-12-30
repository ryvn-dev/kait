@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import java.sql.Connection
import javax.sql.DataSource

/** One database at [url] that workers of any version share; every table name starts with [prefix]. */
class Database(val dialect: JdbcDialect, val url: String, val prefix: String) {

    fun dataSource(busyTimeoutMillis: Int? = null): DataSource = when (dialect) {
        JdbcDialect.Sqlite -> SQLiteDataSource().also {
            it.url = url
            if (busyTimeoutMillis != null) it.setBusyTimeout(busyTimeoutMillis)
        }
        JdbcDialect.PostgreSql -> PGSimpleDataSource().also { it.setURL(url) }
    }

    fun conversations(source: DataSource): JdbcConversationStore =
        JdbcConversationStore(source, dialect, "${prefix}conversations")

    /** Ends every run lease now, as the database's time does once a killed process stopped renewing its own. */
    fun endLeases() = update("UPDATE ${prefix}run_leases SET until_ms = 0 WHERE nonce IS NOT NULL")

    /** [endLeases] for the lease of [run] alone. */
    fun endLease(run: String) = update("UPDATE ${prefix}run_leases SET until_ms = 0 WHERE nonce IS NOT NULL AND run_id = ?", run)

    fun update(sql: String, vararg values: String): Int = connected { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeUpdate()
        }
    }

    fun rows(sql: String, vararg values: String): List<List<String?>> = connected { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { row ->
                buildList { while (row.next()) add((1..row.metaData.columnCount).map { row.getString(it) }) }
            }
        }
    }

    fun <T> connected(block: (Connection) -> T): T = dataSource(LOCK_WAIT_MILLIS).connection.use(block)

    companion object {
        /** Longer than any store transaction, because these statements are not tried again as the store's are. */
        private const val LOCK_WAIT_MILLIS = 60_000

        val storeTables: List<String> = listOf(
            "runs", "steps", "approvals", "schema", "run_leases", "run_record_heads", "run_record_events", "run_record_aliases",
            "run_configs", "limit_totals", "files", "file_chunks",
        )
        val allTables: List<String> = storeTables +
            listOf("conversations", "conversations_hwm", "conversations_schema", "arrivals", "heard")
    }
}

/** The system the tools write to and what a listener heard, in tables beside the store's and never in its transactions. */
class Outside(private val database: Database) {

    fun create() {
        for (table in listOf("arrivals", "heard")) {
            database.update("CREATE TABLE ${database.prefix}$table (run_id TEXT NOT NULL, worker TEXT NOT NULL, what TEXT NOT NULL)")
        }
    }

    fun arrive(runId: String, worker: String, key: String) = add("arrivals", runId, worker, key)

    fun hear(runId: String, worker: String, what: String) = add("heard", runId, worker, what)

    /** The idempotency key of every write of [runId] that reached the outside system, repeated when it came twice. */
    fun arrivals(runId: String): List<String> = whatOf("arrivals", runId)

    fun heard(runId: String): List<String> = whatOf("heard", runId)

    private fun add(table: String, runId: String, worker: String, what: String) {
        database.update("INSERT INTO ${database.prefix}$table VALUES (?, ?, ?)", runId, worker, what)
    }

    private fun whatOf(table: String, runId: String): List<String> =
        database.rows("SELECT what FROM ${database.prefix}$table WHERE run_id = ? ORDER BY what", runId).map { it.single()!! }
}
