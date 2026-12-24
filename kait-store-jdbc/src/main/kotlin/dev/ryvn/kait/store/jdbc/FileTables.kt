@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import java.sql.Connection

/** The two tables of [JdbcFileStore] and its row in the schema marker, for the stores that make them or delete from them. */
internal class FileTables(tablePrefix: String, dialect: JdbcDialect, private val transactions: JdbcTransactions) {
    val files = "${tablePrefix}files"
    val chunks = "${tablePrefix}file_chunks"
    val marker = "${tablePrefix}schema"
    val columns: Map<String, List<String>> = mapOf(
        files to listOf("run_id", "id", "bytes", "saved_ms"),
        chunks to listOf("run_id", "id", "at", "bytes"),
        marker to listOf("name", "version"),
    )
    val schema: List<String>

    private val deleteRunChunksSql = "DELETE FROM $chunks WHERE run_id = ?"
    private val deleteRunFilesSql = "DELETE FROM $files WHERE run_id = ?"

    init {
        val integer = if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT"
        val blob = if (dialect == JdbcDialect.Sqlite) "BLOB" else "BYTEA"
        val schemaName = tablePrefix.substringBeforeLast('.', "")
        val baseName = tablePrefix.substringAfterLast('.')
        val index = if (dialect == JdbcDialect.Sqlite) {
            "${if (schemaName.isEmpty()) "" else "$schemaName."}${baseName}files_by_saved ON ${baseName}files"
        } else {
            "${baseName}files_by_saved ON $files"
        }
        schema = listOf(
            """
            CREATE TABLE IF NOT EXISTS $marker (
                name TEXT NOT NULL PRIMARY KEY,
                version INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $files (
                run_id TEXT NOT NULL,
                id TEXT NOT NULL,
                bytes $integer NOT NULL,
                saved_ms $integer NOT NULL,
                PRIMARY KEY (run_id, id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $chunks (
                run_id TEXT NOT NULL,
                id TEXT NOT NULL,
                at INTEGER NOT NULL,
                bytes $blob NOT NULL,
                PRIMARY KEY (run_id, id, at)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS $index (saved_ms, run_id, id)",
            "INSERT INTO $marker (name, version) VALUES ('$FILES_SCHEMA_COMPONENT', $FILES_SCHEMA_VERSION) ON CONFLICT (name) DO NOTHING",
        )
    }

    /** Creates what is missing inside the caller's transaction and checks the tables; another version of them is KAIT-E217. */
    fun create(connection: Connection) {
        connection.createStatement().use { statement -> statement.execute(schema.first()) }
        transactions.checkRecordedMarker(connection, marker, FILES_SCHEMA_COMPONENT, FILES_SCHEMA_VERSION, "the file tables")
        connection.createStatement().use { statement -> schema.drop(1).dropLast(1).forEach { statement.execute(it) } }
        transactions.checkTables(connection, columns)
        connection.createStatement().use { statement -> statement.execute(schema.last()) }
        transactions.checkMarker(connection, marker, FILES_SCHEMA_COMPONENT, FILES_SCHEMA_VERSION, "the file tables")
    }

    fun exist(connection: Connection): Boolean = transactions.tableExists(connection, files) && transactions.tableExists(connection, chunks)

    /** Deletes every file of [runId] inside the caller's transaction and returns how many there were. */
    fun deleteRun(connection: Connection, runId: String): Int {
        connection.prepareStatement(deleteRunChunksSql).use { it.setString(1, runId); it.executeUpdate() }
        return connection.prepareStatement(deleteRunFilesSql).use { it.setString(1, runId); it.executeUpdate() }
    }
}

internal const val FILES_SCHEMA_COMPONENT = "files"
internal const val FILES_SCHEMA_VERSION = 1
