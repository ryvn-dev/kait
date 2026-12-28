@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.records.DOCUMENT
import dev.ryvn.kait.records.LoggedStore
import dev.ryvn.kait.records.REFERENCE
import dev.ryvn.kait.records.StoredBytesContract
import dev.ryvn.kait.records.TIME
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.time.Clock
import javax.sql.DataSource

/**
 * [StoredBytesContract] over a [JdbcExecutionStore] on SQLite, whose content is every row of its tables as SQL reads them. The
 * calls of the store are those of `InMemoryStoredBytesTest` in kait-core, so they are not kept twice.
 */
class SqliteStoredBytesTest : StoredBytesContract() {
    private val directory: File = Files.createTempDirectory("kait-stored-bytes").toFile()
    private var databases = 0

    override val withCalls: Boolean get() = false

    override fun open(clock: Clock): Storage {
        val source = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "${databases++}.db").path}" }
        val store = JdbcExecutionStore(source, JdbcDialect.Sqlite, clock = clock)
        runBlocking { store.createSchema() }
        val endLeases = { source.execute("UPDATE kait_run_leases SET until_ms = 0 WHERE nonce IS NOT NULL") }
        return Storage(store, endLeases) { _, _ -> rowsOf(source) }
    }

    @AfterEach
    fun deleteDatabases() {
        directory.deleteRecursively()
    }

    private fun DataSource.execute(sql: String): Unit = connection.use { it.createStatement().use { statement -> statement.execute(sql) } }

    private fun rowsOf(source: DataSource): List<String> = source.connection.use { connection ->
        fun rows(sql: String): List<List<Pair<String, String?>>> = connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { row ->
                val names = (1..row.metaData.columnCount).map(row.metaData::getColumnName)
                generateSequence { if (row.next()) names.map { it to row.getString(it) } else null }.toList()
            }
        }
        val tables = rows("SELECT name FROM sqlite_master WHERE type = 'table' AND name <> 'kait_schema' ORDER BY name").map { it.single().second!! }
        tables.flatMap { table -> rows("SELECT * FROM $table ORDER BY rowid").map { row -> "$table " + row.joinToString(" | ") { (name, value) -> "$name=${shown(table, name, value)}" } } }
    }

    /** [value] as it is stored, or what stands for one that another run of the same scenario stores otherwise. */
    private fun shown(table: String, column: String, value: String?): String = when {
        value == null -> "null"
        column == "reference" -> REFERENCE
        column == "updated_at" && !value.startsWith("2020-") -> TIME
        column in databaseTimes && value != "0" && !value.startsWith(YEAR_2020) -> TIME
        table == "kait_run_configs" && column == "payload" -> DOCUMENT
        table == "kait_run_events" && DOCUMENT_KEY in value -> LoggedStore.withoutDocument(Json.decodeFromString<JsonObject>(value)).toString()
        else -> value
    }

    private companion object {
        const val DOCUMENT_KEY = "\"config\":{"

        /** The columns in milliseconds, which a lease fills from the time of the database, and how the time of the clock begins. */
        val databaseTimes = setOf("at_ms", "until_ms", "last_ms")
        const val YEAR_2020 = "15782"
    }
}
