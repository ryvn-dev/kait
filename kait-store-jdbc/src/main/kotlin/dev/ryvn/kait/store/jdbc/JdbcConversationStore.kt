package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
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
 * [ConversationStore] in one SQL table over plain JDBC: each save is a single compare-and-set statement in its own
 * transaction, blocking calls run on [dispatcher] (default [Dispatchers.IO]), the table must exist first ([createSchema]
 * or [schema]), and an invalid [tableName] throws [IllegalArgumentException].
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

    /** `CREATE TABLE IF NOT EXISTS` statement for [tableName] in [dialect]; run it with your migration tool or call [createSchema]. */
    public val schema: String = when (dialect) {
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
    }

    private val selectSql = "SELECT version, payload FROM $tableName WHERE conversation_id = ?"
    private val selectVersionSql = "SELECT version FROM $tableName WHERE conversation_id = ?"
    private val insertSql =
        "INSERT INTO $tableName (conversation_id, version, payload, updated_at) " +
            "VALUES (?, ?, ?, CURRENT_TIMESTAMP) ON CONFLICT (conversation_id) DO NOTHING"
    private val updateSql =
        "UPDATE $tableName SET version = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE conversation_id = ? AND version = ?"

    /** Runs [schema] in one transaction; does nothing when the table already exists, and throws the driver's [SQLException] on failure. */
    public suspend fun createSchema() {
        withContext(dispatcher) {
            transaction { connection ->
                connection.createStatement().use { it.execute(schema) }
            }
        }
    }

    override suspend fun load(conversationId: String): VersionedConversation = withContext(dispatcher) {
        transaction { connection ->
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
            transaction { connection ->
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

    private inline fun <T> transaction(block: (Connection) -> T): T =
        dataSource.connection.use { connection ->
            val autoCommit = connection.autoCommit
            connection.autoCommit = false
            val result = try {
                block(connection).also { connection.commit() }
            } catch (failure: Throwable) {
                try {
                    connection.rollback()
                    connection.autoCommit = autoCommit
                } catch (cleanupFailure: SQLException) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
            connection.autoCommit = autoCommit
            result
        }
}

private val tableNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?")
