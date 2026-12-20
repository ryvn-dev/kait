package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** SQL dialect of a [JdbcConversationStore]; it selects the column types in [JdbcConversationStore.schema]. */
@ExperimentalKaitApi
public enum class JdbcDialect {
    /** SQLite 3.24 or later. */
    Sqlite,

    /** PostgreSQL 9.5 or later. */
    PostgreSql,
}

/**
 * [ConversationStore] in one SQL table and a schema marker (`<tableName>_schema`) over plain JDBC: each save is a
 * single compare-and-set statement in its own transaction; a save the database aborts for contention (PostgreSQL
 * 40001 or 40P01, SQLite BUSY or LOCKED) is run again, store SQL only, at most three times in all, and then throws
 * KAIT-E124. Blocking calls run on [dispatcher] (default [Dispatchers.IO]); call [createSchema] at start-up; an
 * invalid [tableName] throws [IllegalArgumentException].
 */
@ExperimentalKaitApi
public class JdbcConversationStore(
    private val dataSource: DataSource,
    /** SQL dialect of the database behind the data source. */
    public val dialect: JdbcDialect,
    /** Table name, optionally schema-qualified, letters, digits and underscores only; default `kait_conversations`. */
    public val tableName: String = "kait_conversations",
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ConversationStore {

    init {
        require(tableNamePattern.matches(tableName)) {
            "tableName '$tableName' is not a plain SQL identifier. Pass letters, digits and underscores, " +
                "optionally schema-qualified, such as kait_conversations or app.kait_conversations."
        }
    }

    private val marker = "${tableName}_schema"
    private val transactions = JdbcTransactions(dataSource, dialect)
    private val columns = mapOf(
        tableName to listOf("conversation_id", "version", "payload", "updated_at"),
        marker to listOf("name", "version"),
    )

    private val createTables: List<String> = listOf(
        when (dialect) {
            JdbcDialect.Sqlite ->
                """
                CREATE TABLE IF NOT EXISTS $tableName (
                    conversation_id TEXT NOT NULL PRIMARY KEY,
                    version INTEGER NOT NULL,
                    payload TEXT NOT NULL,
                    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """.trimIndent()
            JdbcDialect.PostgreSql ->
                """
                CREATE TABLE IF NOT EXISTS $tableName (
                    conversation_id TEXT NOT NULL PRIMARY KEY,
                    version BIGINT NOT NULL,
                    payload TEXT NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """.trimIndent()
        },
        """
        CREATE TABLE IF NOT EXISTS $marker (
            name TEXT NOT NULL PRIMARY KEY,
            version INTEGER NOT NULL
        )
        """.trimIndent(),
    )

    private val markerRow =
        "INSERT INTO $marker (name, version) VALUES ('$SCHEMA_COMPONENT', $CONVERSATION_SCHEMA_VERSION) ON CONFLICT (name) DO NOTHING"

    /**
     * Statements in [dialect], in order: `CREATE TABLE IF NOT EXISTS` for [tableName] and its schema marker, and the
     * marker row. Run them with your migration tool, and still call [createSchema] at start-up: it creates nothing
     * that exists and checks the tables.
     */
    public val schema: List<String> = createTables + markerRow

    private val selectSql = "SELECT version, payload FROM $tableName WHERE conversation_id = ?"
    private val selectVersionSql = "SELECT version FROM $tableName WHERE conversation_id = ?"
    private val insertSql =
        "INSERT INTO $tableName (conversation_id, version, payload, updated_at) " +
            "VALUES (?, ?, ?, CURRENT_TIMESTAMP) ON CONFLICT (conversation_id) DO NOTHING"
    private val updateSql =
        "UPDATE $tableName SET version = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE conversation_id = ? AND version = ?"

    /**
     * Runs [schema] in one transaction, creating nothing that exists, and checks the tables: a table without the
     * columns this version writes, or a schema marker with another version, throws [KaitConfigurationException]
     * KAIT-E217 and nothing is created. Other failures throw the driver's [SQLException].
     */
    public suspend fun createSchema() {
        withContext(dispatcher) {
            transactions.run { connection ->
                connection.createStatement().use { statement -> createTables.forEach { statement.execute(it) } }
                transactions.checkTables(connection, columns)
                connection.createStatement().use { it.execute(markerRow) }
                transactions.checkMarker(
                    connection, marker, SCHEMA_COMPONENT, CONVERSATION_SCHEMA_VERSION, "the conversation table $tableName",
                )
            }
        }
    }

    override suspend fun load(conversationId: String): VersionedConversation = withContext(dispatcher) {
        transactions.run { connection ->
            connection.prepareStatement(selectSql).use { statement ->
                statement.setString(1, conversationId)
                statement.executeQuery().use { row ->
                    if (!row.next()) {
                        VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
                    } else {
                        VersionedConversation(decodePayload(conversationId, row.getString(2)), row.getLong(1))
                    }
                }
            }
        }
    }

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be VersionedConversation.NO_VERSION (0) or a version returned by load or save; got $expectedVersion."
        }
        val payload = encodePayload(messages)
        val nextVersion = expectedVersion + 1
        return withContext(dispatcher) {
            val contended = { failure: SQLException ->
                val actual = transactions.readAfter(failure) { storedVersion(it, conversationId) } ?: expectedVersion
                throw ConversationVersionConflictException(conversationId, expectedVersion, actual).apply { addSuppressed(failure) }
            }
            transactions.run(contended = contended) { connection ->
                val written = if (expectedVersion == VersionedConversation.NO_VERSION) {
                    connection.prepareStatement(insertSql).use { statement ->
                        statement.setString(1, conversationId)
                        statement.setLong(2, nextVersion)
                        statement.setString(3, payload)
                        statement.executeUpdate()
                    }
                } else {
                    connection.prepareStatement(updateSql).use { statement ->
                        statement.setLong(1, nextVersion)
                        statement.setString(2, payload)
                        statement.setString(3, conversationId)
                        statement.setLong(4, expectedVersion)
                        statement.executeUpdate()
                    }
                }
                if (written != 1) {
                    throw ConversationVersionConflictException(
                        conversationId,
                        expectedVersion,
                        storedVersion(connection, conversationId),
                    )
                }
                nextVersion
            }
        }
    }

    private fun storedVersion(connection: Connection, conversationId: String): Long =
        connection.prepareStatement(selectVersionSql).use { statement ->
            statement.setString(1, conversationId)
            statement.executeQuery().use { row ->
                if (row.next()) row.getLong(1) else VersionedConversation.NO_VERSION
            }
        }

}

private const val SCHEMA_COMPONENT = "conversation"

private val tableNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?")
