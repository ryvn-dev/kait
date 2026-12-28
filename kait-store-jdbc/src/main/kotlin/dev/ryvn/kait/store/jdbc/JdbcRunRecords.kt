@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.util.UUID

/** What a change does when the run's record has no room for its events: it is not made, or made without them, or with them. */
internal enum class WhenFull { Refuse, Skip, Record }

/**
 * The run record tables of a [JdbcExecutionStore]: one head per run (`<prefix>run_record_heads`: record id, next
 * sequence, coverage, sealed), its events (`<prefix>run_record_events`) and the private map from source keys to aliases
 * (`<prefix>run_record_aliases`). Every function runs on the connection of the change it belongs to, so an event
 * commits or rolls back with that change; the head is always the last row a transaction locks.
 */
internal class RunRecordTables(tablePrefix: String, private val dialect: JdbcDialect, integer: String) {
    val heads = "${tablePrefix}run_record_heads"
    val events = "${tablePrefix}run_record_events"
    val aliases = "${tablePrefix}run_record_aliases"

    val columns: Map<String, List<String>> = mapOf(
        heads to listOf("run_id", "record_id", "next_seq", "coverage", "sealed") + addedHeadColumns.keys,
        events to listOf("run_id", "seq", "event_id", "at_ms", "payload"),
        aliases to listOf("run_id", "kind", "source_key", "alias"),
    )

    /** The three tables' `CREATE TABLE` statements: with `IF NOT EXISTS` and every column, or as version 6 made them. */
    private val create: (Boolean) -> List<String> = { current ->
        val exists = if (current) "IF NOT EXISTS " else ""
        val added = if (current) addedHeadColumns.map { (name, type) -> ",\n                $name $type" }.joinToString("") else ""
        listOf(
            """
            CREATE TABLE $exists$heads (
                run_id TEXT NOT NULL PRIMARY KEY,
                record_id TEXT NOT NULL UNIQUE,
                next_seq $integer NOT NULL,
                coverage TEXT NOT NULL,
                sealed INTEGER NOT NULL$added
            )
            """.trimIndent(),
            """
            CREATE TABLE $exists$events (
                run_id TEXT NOT NULL,
                seq $integer NOT NULL,
                event_id TEXT NOT NULL,
                at_ms $integer NOT NULL,
                payload TEXT NOT NULL,
                PRIMARY KEY (run_id, seq),
                UNIQUE (run_id, event_id)
            )
            """.trimIndent(),
            """
            CREATE TABLE $exists$aliases (
                run_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                source_key TEXT NOT NULL,
                alias TEXT NOT NULL,
                PRIMARY KEY (run_id, kind, source_key),
                UNIQUE (run_id, alias)
            )
            """.trimIndent(),
        )
    }

    /** What createSchema runs for the record tables. */
    val createTables: List<String> = create(true)

    /** What migrateSchema runs to create them on version 5 tables, which must not have them yet; [addColumns] follows. */
    val createForMigration: List<String> = create(false)

    /** What migrateSchema runs on the heads of version 6 tables. */
    val addColumns: List<String> = addedHeadColumns.map { (name, type) -> "ALTER TABLE $heads ADD COLUMN $name $type" }

    /** The head migrateSchema gives each stored run, once per run, with a new record id and whether it finished. */
    val insertLegacyHeadSql = "INSERT INTO $heads (run_id, record_id, next_seq, coverage, sealed) VALUES (?, ?, 0, '$COVERAGE_LEGACY', ?)"

    private val insertHeadSql = "INSERT INTO $heads (run_id, record_id, next_seq, coverage, sealed, format, move_table) " +
        "VALUES (?, ?, 0, '$COVERAGE_FROM_CREATION', 0, $RUN_RECORD_FORMAT, $RUN_RECORD_TABLE)"
    private val headExistsSql = "SELECT 1 FROM $heads WHERE run_id = ?"
    private val dropRecordSql = listOf("DELETE FROM $events WHERE run_id = ?", "DELETE FROM $aliases WHERE run_id = ?", "DELETE FROM $heads WHERE run_id = ?")
    private val lockHeadSql = "UPDATE $heads SET next_seq = next_seq WHERE run_id = ?"
    private val selectHeadSql = "SELECT record_id, next_seq, coverage, sealed, format, move_table FROM $heads WHERE run_id = ?"
    private val selectHeadForUpdateSql = selectHeadSql + if (dialect == JdbcDialect.PostgreSql) " FOR UPDATE" else ""
    private val moveHeadSql = "UPDATE $heads SET next_seq = ?, sealed = ?, " +
        "format = CASE WHEN format < $RUN_RECORD_FORMAT THEN $RUN_RECORD_FORMAT ELSE format END, " +
        "move_table = CASE WHEN move_table < $RUN_RECORD_TABLE THEN $RUN_RECORD_TABLE ELSE move_table END " +
        "WHERE run_id = ? AND next_seq = ?"
    private val selectAliasSql = "SELECT alias FROM $aliases WHERE run_id = ? AND kind = ? AND source_key = ?"
    private val countAliasesSql = "SELECT count(*) FROM $aliases WHERE run_id = ? AND kind = ?"
    private val insertAliasSql = "INSERT INTO $aliases (run_id, kind, source_key, alias) VALUES (?, ?, ?, ?)"
    private val insertEventSql = "INSERT INTO $events (run_id, seq, event_id, at_ms, payload) VALUES (?, ?, ?, ?, ?)"
    private val selectEventByIdSql = "SELECT payload FROM $events WHERE run_id = ? AND event_id = ?"
    private val selectEventsSql = "SELECT seq, at_ms, payload FROM $events WHERE run_id = ? AND seq < ? ORDER BY seq"
    val countHeadsSql = "SELECT count(*) FROM $heads"

    class Head(val recordId: String, val nextSeq: Long, val coverage: String, val sealed: Boolean, val format: Long, val table: Long)

    /** Opens the record of a run this transaction created, replacing one left by a run of the same id deleted with SQL. */
    fun open(connection: Connection, runId: String, created: RunEventInput, atMs: Long) {
        if (connection.rows(headExistsSql, runId) { 1 }.isNotEmpty()) drop(connection, runId)
        connection.change(insertHeadSql, runId, UUID.randomUUID().toString())
        record(connection, runId, listOf(created), atMs)
    }

    /** Deletes the record of [runId], its events and its aliases. */
    fun drop(connection: Connection, runId: String) = dropRecordSql.forEach { connection.change(it, runId) }

    /** Locks the head of [runId], last of the rows this transaction locks; null when the run has none. */
    fun lock(connection: Connection, runId: String): Head? {
        if (dialect == JdbcDialect.Sqlite) connection.change(lockHeadSql, runId)
        return connection.rows(selectHeadForUpdateSql, runId, read = ::headOf).singleOrNull()
    }

    /**
     * Records the store's [facts] about a change of [runId] at [atMs], under the head this locks, so they commit or roll
     * back with the change. Throws KAIT-E228 when the run has no head and, unless [whenFull] says otherwise,
     * [IllegalStateException] when the record is full, so the change is not made.
     */
    fun record(connection: Connection, runId: String, facts: List<RunEventInput>, atMs: Long, whenFull: WhenFull = WhenFull.Refuse) {
        if (facts.isEmpty()) return
        val head = lock(connection, runId) ?: throw recordUnreadable(runId, "the run has no row in $heads")
        if (head.sealed) return
        if (head.nextSeq + facts.size > MAX_RUN_EVENTS) {
            when (whenFull) {
                WhenFull.Refuse -> throw recordFull(runId)
                WhenFull.Skip -> return
                WhenFull.Record -> Unit
            }
        }
        write(connection, runId, head, facts.map { it to UUID.randomUUID().toString() }, atMs)
    }

    /**
     * Records [input] under [eventId] after [head], which this transaction locked. Throws [IllegalStateException] when
     * the record is full.
     */
    fun append(connection: Connection, runId: String, head: Head, input: RunEventInput, eventId: String, atMs: Long) {
        if (head.nextSeq >= MAX_RUN_EVENTS) throw recordFull(runId)
        write(connection, runId, head, listOf(input to eventId), atMs)
    }

    /**
     * Adds [inputs] with their event ids after [head] and moves the head, to this version's format and move table when it
     * names earlier ones: what is recorded so far is legal in them.
     */
    private fun write(connection: Connection, runId: String, head: Head, inputs: List<Pair<RunEventInput, String>>, atMs: Long) {
        var seq = head.nextSeq
        var sealed = false
        inputs.forEach { (input, eventId) ->
            val mapped = input.refs.mapValues { (field, source) -> aliasOf(connection, runId, field, source, create = true)!! }
            val payload = storedRunEvent(input, mapped)
            connection.change(insertEventSql, runId, seq, eventId, recordTime(atMs), payload.toString())
            sealed = sealed || sealsRecord(payload)
            seq++
        }
        if (connection.change(moveHeadSql, seq, if (sealed || head.sealed) 1 else 0, runId, head.nextSeq) != 1) {
            throw recordUnreadable(runId, "its head moved while it was locked")
        }
    }

    /**
     * Null when [eventId] was not recorded for [runId]; true when it was, with the payload [input] maps to; false when
     * it was recorded with another one.
     */
    fun repeats(connection: Connection, runId: String, eventId: String, input: RunEventInput): Boolean? {
        val recorded = connection.rows(selectEventByIdSql, runId, eventId) { it.getString(1) }.singleOrNull() ?: return null
        val mapped = input.refs.mapValues { (field, source) -> aliasOf(connection, runId, field, source, create = false) ?: return false }
        return storedRunEvent(input, mapped).toString() == recorded
    }

    /** The head and the events before its next sequence, read on [connection] in one snapshot; null when there is no head. */
    fun read(connection: Connection, runId: String): Pair<Head, List<StoredRunEvent>>? {
        val head = connection.rows(selectHeadSql, runId, read = ::headOf).singleOrNull() ?: return null
        val stored = connection.rows(selectEventsSql, runId, head.nextSeq) { row ->
            val seq = row.getLong(1)
            val payload = runCatching { Json.parseToJsonElement(row.getString(3)) as JsonObject }.getOrNull()
                ?: throw recordUnreadable(runId, "event $seq is not a JSON object")
            StoredRunEvent(seq, row.getLong(2), payload)
        }
        // A hole before the last event is found when the events are replayed; here only the end can be missing.
        val next = (stored.lastOrNull()?.seq ?: -1) + 1
        if (next != head.nextSeq) {
            val last = if (next == 0L) "missing" else "event ${next - 1}"
            throw recordUnreadable(runId, "its next event would be ${head.nextSeq}, but its last stored one is $last")
        }
        return head to stored
    }

    private fun aliasOf(connection: Connection, runId: String, field: String, source: String, create: Boolean): String? {
        val space = aliasSpace(field)
        connection.rows(selectAliasSql, runId, space, source) { it.getString(1) }.singleOrNull()?.let { return it }
        if (!create) return null
        val number = connection.rows(countAliasesSql, runId, space) { it.getLong(1) }.single() + 1
        val alias = runRecordAlias(space, number)
        connection.change(insertAliasSql, runId, space, source, alias)
        return alias
    }

    private fun headOf(row: ResultSet): Head =
        Head(row.getString(1), row.getLong(2), row.getString(3), row.getInt(4) != 0, row.getLong(5), row.getLong(6))
}

/** Columns schema version 7 added to the head: the format of the run's events and the move table its calls follow. */
private val addedHeadColumns: Map<String, String> =
    linkedMapOf("format" to "INTEGER NOT NULL DEFAULT 1", "move_table" to "INTEGER NOT NULL DEFAULT 1")

/** KAIT-E126 for a run the store does not have. */
internal fun runNotFound(runId: String): ExecutionConflictException = ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)

private fun Connection.change(sql: String, vararg parameters: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.fill(parameters)
        statement.executeUpdate()
    }

private fun <T> Connection.rows(sql: String, vararg parameters: Any?, read: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.fill(parameters)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
    }

private fun java.sql.PreparedStatement.fill(parameters: Array<out Any?>) {
    parameters.forEachIndexed { index, value ->
        when (value) {
            null -> setNull(index + 1, Types.VARCHAR)
            is String -> setString(index + 1, value)
            is Long -> setLong(index + 1, value)
            is Int -> setInt(index + 1, value)
            else -> throw IllegalArgumentException("Unsupported SQL parameter type ${value::class}.")
        }
    }
}
