package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
 * [ConversationStore] in one SQL table, a high-water table (`<tableName>_hwm`) and a schema marker
 * (`<tableName>_schema`) over plain JDBC. Each save is one transaction: it locks the conversation's high-water row,
 * compares the stored version with the expected one and writes the high-water version plus one to both tables, so a
 * conversation deleted, by [deleteConversation] or with SQL, and saved again continues from its last version and an
 * earlier version never matches.
 * A save the database aborts for contention (PostgreSQL 40001 or 40P01, SQLite BUSY or LOCKED) is run again, store
 * SQL only, after a short, growing, jittered wait, at most five times in all, and then throws KAIT-E124. Blocking calls run on [dispatcher] (default
 * [Dispatchers.IO]); call [createSchema] at start-up; an invalid [tableName] throws [IllegalArgumentException].
 * With a `codec` ([StoredContentCodec]) the messages go through it, to be encrypted say; conversation ids stay readable.
 */
@ExperimentalKaitApi
public class JdbcConversationStore @JvmOverloads public constructor(
    private val dataSource: DataSource,
    /** SQL dialect of the database behind the data source. */
    public val dialect: JdbcDialect,
    /** Table name, optionally schema-qualified, letters, digits and underscores only; default `kait_conversations`. */
    public val tableName: String = "kait_conversations",
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Most messages a save keeps, the newest ones: older messages are deleted from the database, and so are tool
     * results at the start whose call was cut off. The constructor without this parameter keeps every message.
     */
    public val maxMessages: Int = Int.MAX_VALUE,
    /** What the messages go through, the same one in every process on these tables; null writes them as they are. */
    codec: StoredContentCodec?,
) : ConversationStore {

    /** A store that writes messages as they are; pass `codec` to have them encrypted. */
    @JvmOverloads
    public constructor(
        dataSource: DataSource,
        dialect: JdbcDialect,
        tableName: String = "kait_conversations",
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        maxMessages: Int,
    ) : this(dataSource, dialect, tableName, dispatcher, maxMessages, null)

    /** A store that keeps every message; pass `maxMessages` to bound the row each save rewrites. */
    @JvmOverloads
    public constructor(
        dataSource: DataSource,
        dialect: JdbcDialect,
        tableName: String = "kait_conversations",
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(dataSource, dialect, tableName, dispatcher, Int.MAX_VALUE, null)

    init {
        require(maxMessages > 0) { "maxMessages must be positive; got $maxMessages." }
        require(tableNamePattern.matches(tableName)) {
            "tableName '$tableName' is not a plain SQL identifier. Pass letters, digits and underscores, " +
                "optionally schema-qualified, such as kait_conversations or app.kait_conversations."
        }
    }

    private val marker = "${tableName}_schema"
    private val highWater = "${tableName}_hwm"
    private val transactions = JdbcTransactions(dataSource, dialect)
    private val content = StoredContent(codec) { tableName }
    private val columns = mapOf(
        tableName to listOf("conversation_id", "version", "payload", "updated_at"),
        highWater to listOf("conversation_id", "high"),
        marker to listOf("name", "version"),
    )

    private val createConversations: String = when (dialect) {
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

    private fun createHighWater(ifNotExists: Boolean): String =
        """
        CREATE TABLE ${if (ifNotExists) "IF NOT EXISTS " else ""}$highWater (
            conversation_id TEXT NOT NULL PRIMARY KEY,
            high ${if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT"} NOT NULL CHECK (high >= 0)
        )
        """.trimIndent()

    private val createMarker =
        """
        CREATE TABLE IF NOT EXISTS $marker (
            name TEXT NOT NULL PRIMARY KEY,
            version INTEGER NOT NULL
        )
        """.trimIndent()

    private val markerRow =
        "INSERT INTO $marker (name, version) VALUES ('$SCHEMA_COMPONENT', $CONVERSATION_SCHEMA_VERSION) ON CONFLICT (name) DO NOTHING"

    /**
     * Statements in [dialect], in order: `CREATE TABLE IF NOT EXISTS` for [tableName], its high-water table and its
     * schema marker, and the marker row. Run them with your migration tool, and still call [createSchema] at
     * start-up: it creates nothing that exists and checks the tables.
     */
    public val schema: List<String> = listOf(createConversations, createHighWater(ifNotExists = true), createMarker, markerRow)

    private val lockForMigrationSql = when (dialect) {
        JdbcDialect.PostgreSql -> "LOCK TABLE $tableName, $marker IN ACCESS EXCLUSIVE MODE"
        JdbcDialect.Sqlite -> "UPDATE $marker SET version = version WHERE name = '$SCHEMA_COMPONENT'"
    }
    private val copyVersionsSql = "INSERT INTO $highWater (conversation_id, high) SELECT conversation_id, version FROM $tableName"
    private val moveMarkerSql =
        "UPDATE $marker SET version = $CONVERSATION_SCHEMA_VERSION WHERE name = '$SCHEMA_COMPONENT' AND version = 1"

    /** What [migrateSchema] runs on version 1 tables, in order, with its checks in between; shown in docs/stores.md. */
    internal val migrationFromVersion1: List<String> =
        listOf(lockForMigrationSql, createHighWater(ifNotExists = false), copyVersionsSql, moveMarkerSql)

    private val selectSql = "SELECT version, payload FROM $tableName WHERE conversation_id = ?"
    private val selectVersionSql = "SELECT version FROM $tableName WHERE conversation_id = ?"
    private val insertSql =
        "INSERT INTO $tableName (conversation_id, version, payload, updated_at) " +
            "VALUES (?, ?, ?, CURRENT_TIMESTAMP) ON CONFLICT (conversation_id) DO NOTHING"
    private val updateSql =
        "UPDATE $tableName SET version = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE conversation_id = ? AND version = ?"
    private val claimSql =
        "INSERT INTO $highWater (conversation_id, high) VALUES (?, 0) ON CONFLICT (conversation_id) DO NOTHING"
    private val selectHighSql =
        "SELECT high FROM $highWater WHERE conversation_id = ?" + if (dialect == JdbcDialect.PostgreSql) " FOR UPDATE" else ""
    private val raiseSql = "UPDATE $highWater SET high = ? WHERE conversation_id = ? AND high = ?"
    private val lockHighSql = "UPDATE $highWater SET high = high WHERE conversation_id = ?"
    private val deleteSql = "DELETE FROM $tableName WHERE conversation_id = ?"
    private val unmatchedVersionsSql =
        "SELECT count(*) FROM $tableName c LEFT JOIN $highWater h ON h.conversation_id = c.conversation_id " +
            "WHERE h.high IS NULL OR h.high <> c.version"
    private val negativeHighsSql = "SELECT count(*) FROM $highWater WHERE high < 0"
    private val nonPositiveVersionsSql = "SELECT count(*) FROM $tableName WHERE version <= 0"
    private val countConversationsSql = "SELECT count(*) FROM $tableName"
    private val countHighWaterSql = "SELECT count(*) FROM $highWater"

    /**
     * Runs [schema] in one transaction and checks the tables. On a database without the marker row it creates the
     * three tables, and refuses a conversation table that is already there, since its deleted conversations' versions
     * are unknown. Otherwise it creates nothing: a schema marker with another version, a missing table, a table
     * without the columns or the key this version writes, or a table name too long for PostgreSQL with its suffixes
     * throws [KaitConfigurationException] KAIT-E217 and nothing is created. Version 1 tables move to version 2 with
     * [migrateSchema]. Other failures throw the driver's [SQLException].
     */
    public suspend fun createSchema() {
        checkNameLength()
        withContext(dispatcher) {
            transactions.run { connection ->
                transactions.lockForWriting(connection, marker)
                connection.execute(createMarker)
                val conversationsExist = transactions.tableExists(connection, tableName)
                if (transactions.recordedVersion(connection, marker, SCHEMA_COMPONENT) == null) {
                    if (conversationsExist) throw unmarkedTable()
                    connection.execute(createConversations)
                    connection.execute(createHighWater(ifNotExists = true))
                    connection.execute(markerRow)
                }
                transactions.checkMarker(connection, marker, SCHEMA_COMPONENT, CONVERSATION_SCHEMA_VERSION, tables, migrations)
                transactions.checkTables(connection, columns)
                checkKeys(connection)
            }
        }
    }

    /**
     * Moves tables of schema version 1, written before this change, to version 2 in one transaction, keeping every
     * row: it creates the high-water table, fills it with each stored conversation's version, checks that every row
     * was copied exactly and records version 2. Tables already at version 2 are checked, not changed: a stored version
     * without an equal high-water row, or a negative one, throws KAIT-E227. Call it once, from one process, with every
     * writer stopped, before [createSchema], which refuses version 1 tables until then. Version 1 kept no versions of
     * deleted conversations, so a version loaded before a delete can match again: let callers holding versions from
     * before the move load again. Tables of any other version, or without a schema marker, throw
     * [KaitConfigurationException] KAIT-E217 and nothing is changed. Other failures throw the driver's [SQLException],
     * and nothing is changed either.
     */
    public suspend fun migrateSchema() {
        checkNameLength()
        withContext(dispatcher) {
            transactions.run { connection ->
                transactions.lockForWriting(connection, marker)
                if (!transactions.tableExists(connection, tableName) || !transactions.tableExists(connection, marker)) {
                    throw notMigrated(null)
                }
                connection.execute(lockForMigrationSql)
                when (val recorded = transactions.recordedVersion(connection, marker, SCHEMA_COMPONENT)) {
                    CONVERSATION_SCHEMA_VERSION.toLong() -> {
                        transactions.checkTables(connection, columns)
                        checkKeys(connection)
                        checkHighWater(connection)
                    }
                    1L -> {
                        transactions.checkTables(connection, columns - highWater)
                        if (transactions.tableExists(connection, highWater)) {
                            throw untrusted("Table $highWater already exists, but $marker records schema version 1")
                        }
                        if (connection.count(nonPositiveVersionsSql) > 0) {
                            throw untrusted("Table $tableName holds versions of 0 or less, which no store wrote")
                        }
                        connection.execute(createHighWater(ifNotExists = false))
                        connection.execute(copyVersionsSql)
                        if (connection.count(countHighWaterSql) != connection.count(countConversationsSql)) {
                            throw untrusted("Table $highWater did not receive one row per conversation")
                        }
                        checkHighWater(connection)
                        if (connection.update(moveMarkerSql) != 1) throw notMigrated(recorded)
                        transactions.checkTables(connection, columns)
                    }
                    else -> throw notMigrated(recorded)
                }
            }
        }
    }

    /** [createSchema] for Java and for other code that blocks: the thread that calls waits until the tables are there. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun createSchemaBlocking(): Unit = runBlocking { createSchema() }

    /** [migrateSchema] for Java and for other code that blocks: the thread that calls waits until the tables are moved. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun migrateSchemaBlocking(): Unit = runBlocking { migrateSchema() }

    /** [deleteConversation] for Java and for other code that blocks: the thread that calls waits until the messages are gone. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun deleteConversationBlocking(conversationId: String): Unit = runBlocking { deleteConversation(conversationId) }

    override suspend fun load(conversationId: String): VersionedConversation = withContext(dispatcher) {
        val stored = transactions.run { connection ->
            connection.prepareStatement(selectSql).use { statement ->
                statement.setString(1, conversationId)
                statement.executeQuery().use { row -> if (row.next()) row.getLong(1) to row.getString(2) else null }
            }
        }
        if (stored == null) {
            VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
        } else {
            val (version, payload) = stored
            VersionedConversation(decodePayload(conversationId, content.decode(payload, placeOf(conversationId)), tableName), version)
        }
    }

    private fun placeOf(conversationId: String) = StoredPlace("conversations", "payload", listOf(conversationId))

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be VersionedConversation.NO_VERSION (0) or a version returned by load or save; got $expectedVersion."
        }
        return withContext(dispatcher) {
            val payload = content.encode(encodePayload(if (messages.size > maxMessages) newest(messages) else messages), placeOf(conversationId))
            val contended = { failure: SQLException ->
                val actual = transactions.readAfter(failure) { storedVersion(it, conversationId) } ?: expectedVersion
                throw ConversationVersionConflictException(conversationId, expectedVersion, actual).apply { addSuppressed(failure) }
            }
            transactions.run(contended = contended) { connection ->
                val nextVersion = allocate(connection, conversationId, expectedVersion)
                val written = if (expectedVersion == VersionedConversation.NO_VERSION) {
                    connection.update(insertSql, conversationId, nextVersion, payload)
                } else {
                    connection.update(updateSql, nextVersion, payload, conversationId, expectedVersion)
                }
                if (written != 1) conflict(connection, conversationId, expectedVersion)
                nextVersion
            }
        }
    }

    /**
     * Deletes the messages of [conversationId]; without such a conversation it changes nothing and throws nothing. The id
     * stays in the high-water table with its last version, so make ids opaque: no name or address of a person. A run that
     * loaded the conversation before cannot bring it back, also not once it was started anew: its save throws KAIT-E124.
     * A run that loads after the delete, or loaded before the first save, starts it anew, above the last version. A turn
     * keeps messages in the execution store too, until [JdbcExecutionStore.deleteFinishedRuns] deletes its run. A
     * high-water row that does not match the stored version throws KAIT-E227 and nothing is deleted. Other failures throw
     * the driver's [SQLException].
     */
    public suspend fun deleteConversation(conversationId: String) {
        withContext(dispatcher) {
            transactions.run(waitsForWriters = true) { connection ->
                connection.update(lockHighSql, conversationId)
                val stored = storedVersion(connection, conversationId)
                if (stored != VersionedConversation.NO_VERSION) {
                    val high = connection.query(selectHighSql, conversationId)
                    if (high != stored) {
                        throw untrustedVersion(conversationId, stored, high, "could hand out a version of it twice after a delete, and nothing was deleted")
                    }
                    connection.update(deleteSql, conversationId)
                }
            }
        }
    }

    /** The rule the in-memory stores trim by. */
    private fun newest(messages: List<Message>): List<Message> =
        messages.takeLast(maxMessages).dropWhile { it is Message.ToolOutput }

    /**
     * Takes [conversationId]'s high-water row, locked until the transaction ends, checks that the stored version is
     * [expectedVersion] and that the row matches it, and raises the row by one: the version this save writes.
     */
    private fun allocate(connection: Connection, conversationId: String, expectedVersion: Long): Long {
        connection.update(claimSql, conversationId)
        val high = connection.query(selectHighSql, conversationId)
        val stored = storedVersion(connection, conversationId)
        if (stored != expectedVersion) throw ConversationVersionConflictException(conversationId, expectedVersion, stored)
        if (high == null || high < 0 || (stored != VersionedConversation.NO_VERSION && high != stored) || high == Long.MAX_VALUE) {
            throw untrustedVersion(conversationId, stored, high)
        }
        if (connection.update(raiseSql, high + 1, conversationId, high) != 1) throw untrustedVersion(conversationId, stored, high)
        return high + 1
    }

    private fun conflict(connection: Connection, conversationId: String, expected: Long): Nothing =
        throw ConversationVersionConflictException(conversationId, expected, storedVersion(connection, conversationId))

    private fun storedVersion(connection: Connection, conversationId: String): Long =
        connection.query(selectVersionSql, conversationId) ?: VersionedConversation.NO_VERSION

    /** Statements whose `ON CONFLICT (conversation_id)` needs that column to be the table's key, run on no rows. */
    private fun checkKeys(connection: Connection) {
        listOf(
            tableName to "INSERT INTO $tableName (conversation_id, version, payload, updated_at) " +
                "SELECT conversation_id, version, payload, updated_at FROM $tableName WHERE 1 = 0 ON CONFLICT (conversation_id) DO NOTHING",
            highWater to "INSERT INTO $highWater (conversation_id, high) " +
                "SELECT conversation_id, high FROM $highWater WHERE 1 = 0 ON CONFLICT (conversation_id) DO NOTHING",
        ).forEach { (table, sql) ->
            try {
                connection.execute(sql)
            } catch (failure: SQLException) {
                if (transactions.isContention(failure)) throw failure
                throw KaitConfigurationException(
                    "KAIT-E217",
                    "Table $table does not have conversation_id as its primary key, which this version of " +
                        "kait-store-jdbc needs; the database said: ${failure.message}. It was made by hand, and nothing " +
                        "was created. Change it to the statements in store.schema, or pass another table name.",
                    failure,
                )
            }
        }
    }

    private fun checkHighWater(connection: Connection) {
        if (connection.count(unmatchedVersionsSql) > 0 || connection.count(negativeHighsSql) > 0) {
            throw untrusted("A conversation in $tableName has no row in $highWater with its version, or $highWater holds a negative one")
        }
    }

    private fun checkNameLength() {
        if (dialect != JdbcDialect.PostgreSql) return
        val longest = tableName.substringAfterLast('.').length + "_schema".length
        if (longest > POSTGRES_NAME_BYTES) {
            throw KaitConfigurationException(
                "KAIT-E217",
                "Table name '$tableName' is too long for PostgreSQL: with the suffix _schema its last part takes " +
                    "$longest bytes, and PostgreSQL cuts names at $POSTGRES_NAME_BYTES, so two of the store's tables " +
                    "could get one name. Nothing was created; pass a table name whose last part has at most " +
                    "${POSTGRES_NAME_BYTES - "_schema".length} characters.",
            )
        }
    }

    private val tables get() = "the conversation tables $tableName and $highWater"

    private fun unmarkedTable(): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E217",
        "Table $tableName exists but $marker records no schema version for it, so it was made by hand or by another " +
            "program, and the versions of conversations deleted from it are unknown; nothing was created. Pass another " +
            "table name so that new tables are created, or create the tables with the statements in store.schema.",
    )

    private fun notMigrated(recorded: Long?): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E217",
        "Table $marker records schema version $recorded for the conversation table $tableName; migrateSchema moves " +
            "version 1 tables to version $CONVERSATION_SCHEMA_VERSION only, and nothing was changed. Use the " +
            "kait-store-jdbc version that wrote these tables, or pass another table name so that new tables are created.",
    )

    private fun untrusted(found: String): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E227",
        "$found, so this store cannot tell which versions were handed out, and nothing was changed. Compare both " +
            "tables with a backup taken with writers stopped and correct them by hand: a high-water row is never " +
            "below its conversation's last version.",
    )

    private fun untrustedVersion(
        conversationId: String,
        stored: Long,
        high: Long?,
        consequence: String = "cannot give it a version no earlier save had, and nothing was saved",
    ): KaitConfigurationException {
        val state = if (stored == VersionedConversation.NO_VERSION) "is not stored" else "is stored at version $stored"
        val fix = if (high == Long.MAX_VALUE) {
            "It has used every version: save it under another conversation id."
        } else {
            "Stop the writers and set the high-water row, and the stored row if there is one, to the greater of the " +
                "two versions, or the high-water row to 0 when nothing is stored and it is negative; never lower it."
        }
        return KaitConfigurationException(
            "KAIT-E227",
            "Conversation '$conversationId' $state, but its row in $highWater records version $high, so this store " +
                "$consequence. $fix",
        )
    }
}

private const val SCHEMA_COMPONENT = "conversation"

/** Longest name PostgreSQL keeps, in bytes; it cuts longer ones. */
private const val POSTGRES_NAME_BYTES = 63

/** Versions [JdbcConversationStore.migrateSchema] moves to the current one. */
private val migrations: Map<Int, String> = mapOf(1 to "migrateSchema()")

private val tableNamePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?")

private fun Connection.execute(sql: String) {
    createStatement().use { it.execute(sql) }
}

private fun Connection.update(sql: String, vararg parameters: Any): Int =
    prepareStatement(sql).use { statement ->
        parameters.forEachIndexed { index, value ->
            when (value) {
                is String -> statement.setString(index + 1, value)
                is Long -> statement.setLong(index + 1, value)
                else -> throw IllegalArgumentException("Unsupported SQL parameter type ${value::class}.")
            }
        }
        statement.executeUpdate()
    }

/** The first column of the single row [sql] selects for [conversationId], or null when there is none. */
private fun Connection.query(sql: String, conversationId: String): Long? =
    prepareStatement(sql).use { statement ->
        statement.setString(1, conversationId)
        statement.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
    }

private fun Connection.count(sql: String): Long =
    createStatement().use { statement -> statement.executeQuery(sql).use { row -> row.next(); row.getLong(1) } }
