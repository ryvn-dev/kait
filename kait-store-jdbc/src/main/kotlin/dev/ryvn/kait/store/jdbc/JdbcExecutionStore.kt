package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * [ExecutionStore] in three SQL tables (`<prefix>runs`, `<prefix>steps`, `<prefix>approvals`) and a schema marker
 * (`<prefix>schema`) over plain JDBC. Each change is one transaction that first moves the run row's version with
 * `UPDATE ... WHERE version = ?`, so two connections or processes changing one run are serialized by the database and
 * the loser gets KAIT-E126; a transaction the database aborts for contention (PostgreSQL 40001 or 40P01, SQLite BUSY
 * or LOCKED) is run again, store SQL only, at most three times in all, and then also ends in KAIT-E126. A load is one
 * read transaction (repeatable read on PostgreSQL). Blocking calls run on [dispatcher] (default [Dispatchers.IO]);
 * the store's time ([now]), which approval expiry and a started step's [StepRecord.Started.startedAt] are read at,
 * is [clock] when one is passed, and otherwise the database's: one `SELECT CURRENT_TIMESTAMP` on PostgreSQL, so every
 * process over one server reads the server's time, and `SELECT strftime('%Y-%m-%d %H:%M:%f', 'now')` on SQLite, which
 * is the clock of the host running the process. Call [createSchema] at start-up; an invalid [tablePrefix] throws
 * [IllegalArgumentException].
 */
@ExperimentalKaitApi
public class JdbcExecutionStore(
    private val dataSource: DataSource,
    /** SQL dialect of the database behind the data source. */
    public val dialect: JdbcDialect,
    /** Prefix of the three table names, optionally schema-qualified, letters, digits and underscores only; default `kait_`. */
    public val tablePrefix: String = "kait_",
    private val clock: Clock? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ExecutionStore {

    init {
        require(prefixPattern.matches(tablePrefix)) {
            "tablePrefix '$tablePrefix' is not a plain SQL identifier prefix. Pass letters, digits and underscores, " +
                "optionally schema-qualified, such as kait_ or app.kait_."
        }
    }

    private enum class StepChange { Start, Complete, Fail }

    private sealed interface Decision {
        class Decided(val record: ApprovalRecord) : Decision
        object Expired : Decision
    }

    private class RunRow(val version: Long, val status: RunStatus, val payload: String)

    private class ApprovalRow(
        val approvalId: String,
        val state: ApprovalState,
        val payload: StoredApprovalPayload,
        val decidedBy: String?,
        val decidedAt: Instant?,
        val editedArguments: JsonObject?,
    )

    private val runs = "${tablePrefix}runs"
    private val steps = "${tablePrefix}steps"
    private val approvals = "${tablePrefix}approvals"
    private val marker = "${tablePrefix}schema"
    private val transactions = JdbcTransactions(dataSource, dialect)
    private val columns = mapOf(
        runs to listOf("run_id", "version", "status", "payload", "updated_at"),
        steps to listOf("run_id", "step_id", "step_version", "state", "run_version", "payload", "updated_at"),
        approvals to listOf("run_id", "approval_id", "state", "run_version", "payload", "decided_by", "decided_at", "updated_at") +
            addedApprovalColumns.keys,
        marker to listOf("name", "version"),
    )

    private val createTables: List<String>

    private val afterTables: List<String>

    private val approvalIndexes: List<String>

    private val migrationFromVersion3: List<String>

    /**
     * Statements in [dialect], in order: `CREATE TABLE IF NOT EXISTS` for the three tables and the schema marker,
     * `CREATE INDEX IF NOT EXISTS`, and the marker row. Run them with your migration tool, and still call
     * [createSchema] at start-up: it creates nothing that exists and checks the tables.
     */
    public val schema: List<String>

    init {
        val integer = if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT"
        val timestamp = if (dialect == JdbcDialect.Sqlite) "TEXT" else "TIMESTAMP WITH TIME ZONE"
        val schemaName = tablePrefix.substringBeforeLast('.', "")
        val baseName = tablePrefix.substringAfterLast('.')
        fun index(name: String, table: String, columns: String, unique: Boolean = false): String {
            val create = if (unique) "CREATE UNIQUE INDEX IF NOT EXISTS" else "CREATE INDEX IF NOT EXISTS"
            return if (dialect == JdbcDialect.Sqlite) {
                "$create ${if (schemaName.isEmpty()) "" else "$schemaName."}$baseName$name ON $baseName$table ($columns)"
            } else {
                "$create $baseName$name ON $tablePrefix$table ($columns)"
            }
        }
        val statusIndex = index("runs_by_status", "runs", "status, run_id")
        approvalIndexes = listOf(
            index("approvals_by_reference", "approvals", "reference", unique = true),
            index("approvals_by_expiry", "approvals", "expires_at, run_id, approval_id"),
        )
        createTables = listOf(
            """
            CREATE TABLE IF NOT EXISTS $runs (
                run_id TEXT NOT NULL PRIMARY KEY,
                version $integer NOT NULL,
                status TEXT NOT NULL,
                payload TEXT NOT NULL,
                updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $steps (
                run_id TEXT NOT NULL,
                step_id TEXT NOT NULL,
                step_version INTEGER NOT NULL,
                state TEXT NOT NULL,
                run_version $integer NOT NULL,
                payload TEXT NOT NULL,
                updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (run_id, step_id, step_version)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $approvals (
                run_id TEXT NOT NULL,
                approval_id TEXT NOT NULL,
                state TEXT NOT NULL,
                run_version $integer NOT NULL,
                payload TEXT NOT NULL,
                decided_by TEXT,
                decided_at TEXT,
                updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                ${addedApprovalColumns.entries.joinToString(",\n                ") { (name, type) -> "$name ${type(integer)}" }},
                PRIMARY KEY (run_id, approval_id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $marker (
                name TEXT NOT NULL PRIMARY KEY,
                version INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        afterTables = listOf(statusIndex) + approvalIndexes + listOf(
            "INSERT INTO $marker (name, version) VALUES ('$SCHEMA_COMPONENT', $EXECUTION_SCHEMA_VERSION) " +
                "ON CONFLICT (name) DO NOTHING",
        )
        schema = createTables + afterTables
        migrationFromVersion3 = addedApprovalColumns.map { (name, type) -> "ALTER TABLE $approvals ADD COLUMN $name ${type(integer)}" }
    }

    private val currentTimeSql = when (dialect) {
        JdbcDialect.Sqlite -> "SELECT strftime('%Y-%m-%d %H:%M:%f', 'now')"
        JdbcDialect.PostgreSql -> "SELECT CURRENT_TIMESTAMP"
    }

    private val selectRunSql = "SELECT version, status, payload FROM $runs WHERE run_id = ?"
    private val listFirstSql =
        "SELECT run_id, version, status, payload FROM $runs WHERE status IN ('running', 'waiting') ORDER BY run_id LIMIT ?"
    private val listAfterSql =
        "SELECT run_id, version, status, payload FROM $runs WHERE status IN ('running', 'waiting') AND run_id > ? " +
            "ORDER BY run_id LIMIT ?"
    private val insertRunSql =
        "INSERT INTO $runs (run_id, version, status, payload, updated_at) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (run_id) DO NOTHING"
    private val updateRunSql =
        "UPDATE $runs SET version = ?, status = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND version = ? AND status <> '$RUN_FINISHED'"
    private val bumpRunSql =
        "UPDATE $runs SET version = ?, updated_at = CURRENT_TIMESTAMP WHERE run_id = ? AND version = ? AND status <> '$RUN_FINISHED'"
    private val selectStepsSql =
        "SELECT step_id, step_version, state, run_version, payload, updated_at FROM $steps WHERE run_id = ? ORDER BY run_version"
    private val selectStepSql =
        "SELECT step_id, step_version, state, run_version, payload, updated_at FROM $steps WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val insertStepSql =
        "INSERT INTO $steps (run_id, step_id, step_version, state, run_version, payload, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?)"
    private val updateStepSql =
        "UPDATE $steps SET state = ?, run_version = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val selectApprovalsSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments FROM $approvals WHERE run_id = ? " +
            "ORDER BY run_version, approval_id"
    private val selectApprovalSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments FROM $approvals WHERE run_id = ? AND approval_id = ?"
    private val insertApprovalSql =
        "INSERT INTO $approvals (run_id, approval_id, state, run_version, payload, updated_at, reference, tenant, principal, expires_at) " +
            "VALUES (?, ?, 'pending', ?, ?, CURRENT_TIMESTAMP, ?, ?, ?, ?) " +
            "ON CONFLICT (run_id, approval_id) DO NOTHING"
    private val selectMarkerForMigrationSql =
        "SELECT version FROM $marker WHERE name = '$SCHEMA_COMPONENT'" + if (dialect == JdbcDialect.PostgreSql) " FOR UPDATE" else ""
    private val selectApprovalPayloadsSql = "SELECT run_id, approval_id, payload FROM $approvals"
    private val selectReferenceSql = "SELECT reference FROM $approvals WHERE run_id = ? AND approval_id = ?"
    private val selectApprovalByReferenceSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments, run_id FROM $approvals WHERE reference = ?"
    private val fillApprovalSql =
        "UPDATE $approvals SET reference = ?, tenant = ?, principal = ?, expires_at = ? WHERE run_id = ? AND approval_id = ?"
    private val moveMarkerSql =
        "UPDATE $marker SET version = $EXECUTION_SCHEMA_VERSION WHERE name = '$SCHEMA_COMPONENT' AND version = 3"
    private val selectRunForDecisionSql =
        "SELECT status, version FROM $runs WHERE run_id = ?" + if (dialect == JdbcDialect.PostgreSql) " FOR SHARE" else ""
    private val decideApprovalSql =
        "UPDATE $approvals SET state = ?, decided_by = ?, decided_at = ?, edited_arguments = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND approval_id = ? AND state = 'pending'"
    private val expireApprovalSql =
        "UPDATE $approvals SET state = 'expired', decided_by = NULL, decided_at = NULL, edited_arguments = NULL, " +
            "updated_at = CURRENT_TIMESTAMP WHERE run_id = ? AND approval_id = ?"

    /**
     * Runs [schema] in one transaction, creating nothing that exists, and checks the tables: a table without the
     * columns this version writes, or a schema marker with another version, throws [KaitConfigurationException]
     * KAIT-E217 and nothing is created. Other failures throw the driver's [SQLException].
     */
    public suspend fun createSchema() {
        withContext(dispatcher) {
            transactions.run { connection ->
                connection.createStatement().use { statement -> createTables.forEach { statement.execute(it) } }
                transactions.checkRecordedMarker(
                    connection, marker, SCHEMA_COMPONENT, EXECUTION_SCHEMA_VERSION, "the execution tables", migrations,
                )
                transactions.checkTables(connection, columns)
                connection.createStatement().use { statement -> afterTables.forEach { statement.execute(it) } }
                transactions.checkMarker(
                    connection, marker, SCHEMA_COMPONENT, EXECUTION_SCHEMA_VERSION, "the execution tables", migrations,
                )
            }
        }
    }

    /**
     * Moves tables of schema version 3, written before this change, to version 4 in one transaction, keeping every row:
     * it adds the approval columns version 4 lists approvals by and resolves references with, fills them for the
     * approvals already stored, each with a new reference, creates their indexes and records version 4. Tables already
     * at version 4 are left as they are. Call it once, from one process, before [createSchema], which refuses version 3
     * tables until then; tables of any other version, or without a schema marker, throw [KaitConfigurationException]
     * KAIT-E217 and nothing is changed. Other failures throw the driver's [SQLException], and nothing is changed either.
     */
    public suspend fun migrateSchema() {
        withContext(dispatcher) {
            transactions.run { connection ->
                val recorded = try {
                    connection.query(selectMarkerForMigrationSql) { it.getLong(1) }.singleOrNull()
                } catch (missing: SQLException) {
                    if (transactions.isContention(missing)) throw missing
                    null
                }
                if (recorded == EXECUTION_SCHEMA_VERSION.toLong()) return@run
                if (recorded != 3L) {
                    throw KaitConfigurationException(
                        "KAIT-E217",
                        "Table $marker records schema version $recorded for the execution tables; migrateSchema moves " +
                            "version 3 tables to version $EXECUTION_SCHEMA_VERSION only, and nothing was changed. Use " +
                            "the kait-store-jdbc version that wrote these tables, or pass another table name or prefix " +
                            "so that new tables are created.",
                    )
                }
                connection.createStatement().use { statement -> migrationFromVersion3.forEach { statement.execute(it) } }
                val stored = connection.query(selectApprovalPayloadsSql) { row ->
                    Triple(row.getString(1), row.getString(2), row.getString(3))
                }
                stored.forEach { (runId, approvalId, payload) ->
                    val approval = decodeApprovalPayload(runId, approvalId, payload)
                    connection.update(
                        fillApprovalSql, newReference(), approval.binding.tenant, approval.binding.principal,
                        approval.expiresAt.toEpochMilli(), runId, approvalId,
                    )
                }
                connection.createStatement().use { statement -> approvalIndexes.forEach { statement.execute(it) } }
                connection.update(moveMarkerSql)
                transactions.checkTables(connection, columns)
            }
        }
    }

    override suspend fun loadRun(runId: String): StoredRun? {
        return withContext(dispatcher) {
            transactions.run(consistentRead = true) { connection ->
                val run = readRun(connection, runId) ?: return@run null
                val now = timeOn(connection)
                val stepRecords = connection.query(selectStepsSql, runId) { row -> stepOf(runId, row) }
                val approvalRecords = connection.query(selectApprovalsSql, runId) { row -> approvalOf(runId, row).toRecord(now) }
                StoredRun(
                    RunSnapshot(runId, run.status, decodeRunPayload(runId, run.payload), run.version),
                    stepRecords,
                    approvalRecords,
                )
            }
        }
    }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> {
        require(limit > 0) { "limit must be positive; got $limit." }
        return withContext(dispatcher) {
            transactions.run { connection ->
                val read = { row: ResultSet ->
                    val runId = row.getString(1)
                    RunSnapshot(runId, runStatusOf(runId, row.getString(3)), decodeRunPayload(runId, row.getString(4)), row.getLong(2))
                }
                if (afterRunId == null) connection.query(listFirstSql, limit, read = read)
                else connection.query(listAfterSql, afterRunId, limit, read = read)
            }
        }
    }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be RunSnapshot.NO_VERSION (0) or a version returned by the store; got $expectedVersion."
        }
        val payload = encodeRunPayload(state)
        val next = expectedVersion + 1
        return withContext(dispatcher) {
            transactions.run(contended = { contention(runId, expectedVersion, it) }) { connection ->
                val written = if (expectedVersion == RunSnapshot.NO_VERSION) {
                    connection.update(insertRunSql, runId, next, runStatusColumn(status), payload)
                } else {
                    connection.update(updateRunSql, next, runStatusColumn(status), payload, runId, expectedVersion)
                }
                if (written != 1) throw runConflict(connection, runId, expectedVersion)
                next
            }
        }
    }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Start, intent, expectedVersion)

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Complete, result, expectedVersion)

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Fail, error, expectedVersion)

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long {
        requireRecordedVersion(expectedVersion)
        require(approvalId.isNotBlank()) { "approvalId must not be blank; pass a new unique id such as a UUID." }
        require(runId == binding.runId) {
            "binding.runId '${binding.runId}' is not runId '$runId'; build the ApprovalBinding for the run that requests the approval."
        }
        require(now().isBefore(expiresAt)) {
            "expiresAt $expiresAt is not in the future; pass the instant until which the approved data stays valid."
        }
        val payload = encodeApprovalPayload(binding, expiresAt)
        val next = expectedVersion + 1
        return withContext(dispatcher) {
            transactions.run(contended = { contention(runId, expectedVersion, it) }) { connection ->
                if (connection.update(bumpRunSql, next, runId, expectedVersion) != 1) {
                    throw runConflict(connection, runId, expectedVersion)
                }
                val inserted = connection.update(
                    insertApprovalSql, runId, approvalId, next, payload, newReference(), binding.tenant, binding.principal,
                    expiresAt.toEpochMilli(),
                )
                if (inserted != 1) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExists, approvalId = approvalId)
                }
                next
            }
        }
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        decide(runId, approvalId, approved, decidedBy, null)

    override suspend fun approveWithArguments(
        runId: String,
        approvalId: String,
        arguments: JsonObject,
        decidedBy: String,
    ): ApprovalRecord? = decide(runId, approvalId, approved = true, decidedBy, arguments)

    private suspend fun decide(runId: String, approvalId: String, approved: Boolean, decidedBy: String, edited: JsonObject?): ApprovalRecord? {
        require(decidedBy.isNotBlank()) { "decidedBy must name who decided, such as the approver's principal id." }
        val state = approvalStateColumn(if (approved) ApprovalState.Approved else ApprovalState.Denied)
        val editedColumn = edited?.let(::encodeEditedArguments)
        val decision = withContext(dispatcher) {
            transactions.run(contended = { contention(runId, null, it) }) { connection ->
                val now = timeOn(connection)
                val decided = connection.update(decideApprovalSql, state, decidedBy, now.toString(), editedColumn, runId, approvalId) == 1
                val row = connection.query(selectApprovalSql, runId, approvalId) { approvalOf(runId, it) }.singleOrNull()
                    ?: return@run null
                if (decided) {
                    val run = connection.query(selectRunForDecisionSql, runId) { it.getString(1) to it.getLong(2) }.singleOrNull()
                    if (run?.first == RUN_FINISHED) {
                        throw ExecutionConflictException(
                            runId,
                            ExecutionConflictReason.RunFinished,
                            actualVersion = run.second,
                            approvalId = approvalId,
                        )
                    }
                }
                when {
                    !decided && row.state == ApprovalState.Expired ->
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
                    !decided ->
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalDecided, approvalId = approvalId)
                    !now.isBefore(row.payload.expiresAt) -> {
                        connection.update(expireApprovalSql, runId, approvalId)
                        Decision.Expired
                    }
                    else -> Decision.Decided(row.toRecord(now))
                }
            }
        }
        return when (decision) {
            null -> null
            is Decision.Decided -> decision.record
            Decision.Expired -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
        }
    }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? {
        return withContext(dispatcher) {
            transactions.run { connection ->
                val now = timeOn(connection)
                connection.query(selectApprovalSql, runId, approvalId) { approvalOf(runId, it) }.singleOrNull()?.toRecord(now)
            }
        }
    }

    override suspend fun approvalReference(runId: String, approvalId: String): String? {
        return withContext(dispatcher) {
            transactions.run { connection -> connection.query(selectReferenceSql, runId, approvalId) { it.getString(1) }.singleOrNull() }
        }
    }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? {
        if (reference.isEmpty()) return null
        return withContext(dispatcher) {
            transactions.run { connection ->
                val now = timeOn(connection)
                connection.query(selectApprovalByReferenceSql, reference) { row -> approvalOf(row.getString(7), row).toRecord(now) }
                    .singleOrNull()
            }
        }
    }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> {
        require(limit > 0) { "limit must be positive; got $limit." }
        val where = StringBuilder("r.status <> '$RUN_FINISHED'")
        val parameters = ArrayList<Any?>()
        fun narrow(clause: String, vararg values: Any?) {
            where.append(" AND ").append(clause)
            parameters.addAll(values)
        }
        runId?.let { narrow("a.run_id = ?", it) }
        tenant?.let { narrow("a.tenant = ?", it) }
        principal?.let { narrow("a.principal = ?", it) }
        expiresBefore?.let { narrow("a.expires_at < ?", it.toEpochMilli()) }
        after?.let {
            val at = it.expiresAt.toEpochMilli()
            val run = it.binding.runId
            narrow("(a.expires_at > ? OR (a.expires_at = ? AND (a.run_id > ? OR (a.run_id = ? AND a.approval_id > ?))))", at, at, run, run, it.approvalId)
        }
        parameters += limit
        val sql = "SELECT a.approval_id, a.state, a.payload, a.decided_by, a.decided_at, a.edited_arguments, a.run_id " +
            "FROM $approvals a JOIN $runs r ON r.run_id = a.run_id WHERE $where " +
            "ORDER BY a.expires_at, a.run_id, a.approval_id LIMIT ?"
        return withContext(dispatcher) {
            transactions.run(consistentRead = true) { connection ->
                val now = timeOn(connection)
                connection.query(sql, *parameters.toTypedArray()) { row -> approvalOf(row.getString(7), row).toRecord(now) }
            }
        }
    }

    override suspend fun now(): Instant =
        clock?.instant() ?: withContext(dispatcher) { transactions.run { connection -> databaseTime(connection) } }

    /** [clock]'s instant, or the database's time read on [connection] when no clock was passed. */
    private fun timeOn(connection: Connection): Instant = clock?.instant() ?: databaseTime(connection)

    private fun databaseTime(connection: Connection): Instant =
        connection.query(currentTimeSql) { timestampOf(it, 1) }.singleOrNull()
            ?: throw SQLException("The database returned no readable time for: $currentTimeSql")

    private suspend fun changeStep(
        runId: String,
        step: StepKey,
        change: StepChange,
        payload: JsonElement,
        expectedVersion: Long,
    ): Long {
        requireRecordedVersion(expectedVersion)
        val next = expectedVersion + 1
        return withContext(dispatcher) {
            transactions.run(contended = { contention(runId, expectedVersion, it) }) { connection ->
                val moved = connection.update(bumpRunSql, next, runId, expectedVersion) == 1
                val existing = connection.query(selectStepSql, runId, step.id, step.version) { stepOf(runId, it) }.singleOrNull()
                if (existing != null && repeats(existing, change, payload)) {
                    connection.rollback()
                    return@run existing.runVersion
                }
                if (!moved) throw runConflict(connection, runId, expectedVersion)
                when (existing) {
                    null -> Unit
                    is StepRecord.Started -> if (change == StepChange.Start) {
                        throw ExecutionConflictException(runId, ExecutionConflictReason.StepOutcomeUnknown, step = step)
                    }
                    is StepRecord.Completed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepCompleted, step = step)
                    is StepRecord.Failed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepFailed, step = step)
                }
                val record = when (change) {
                    StepChange.Start -> StepRecord.Started(step, payload, next)
                    StepChange.Complete -> StepRecord.Completed(step, existing?.intent, payload, next)
                    StepChange.Fail -> StepRecord.Failed(step, existing?.intent, payload, next)
                }
                val stored = encodeStepPayload(record)
                if (existing == null) {
                    connection.update(insertStepSql, runId, step.id, step.version, stepStateColumn(record), next, stored, timestampParameter(timeOn(connection)))
                } else {
                    connection.update(updateStepSql, stepStateColumn(record), next, stored, runId, step.id, step.version)
                }
                next
            }
        }
    }

    private fun repeats(existing: StepRecord, change: StepChange, payload: JsonElement): Boolean = when (change) {
        StepChange.Start -> false
        StepChange.Complete -> existing is StepRecord.Completed && existing.result == payload
        StepChange.Fail -> existing is StepRecord.Failed && existing.error == payload
    }

    private fun runConflict(connection: Connection, runId: String, expectedVersion: Long): ExecutionConflictException {
        val run = readRun(connection, runId)
        return if (run?.status == RunStatus.Finished) {
            ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, expectedVersion, run.version)
        } else {
            ExecutionConflictException(runId, ExecutionConflictReason.StaleVersion, expectedVersion, run?.version ?: RunSnapshot.NO_VERSION)
        }
    }

    private fun readRun(connection: Connection, runId: String): RunRow? =
        connection.query(selectRunSql, runId) { row ->
            RunRow(row.getLong(1), runStatusOf(runId, row.getString(2)), row.getString(3))
        }.singleOrNull()

    private fun stepOf(runId: String, row: ResultSet): StepRecord =
        when (val record = decodeStepRecord(runId, StepKey(row.getString(1), row.getInt(2)), row.getString(3), row.getLong(4), row.getString(5))) {
            is StepRecord.Started -> record.withStartedAt(timestampOf(row, 6))
            else -> record
        }

    /** A step's `updated_at`: TEXT in SQLite's `YYYY-MM-DD HH:MM:SS[.SSS]` form in UTC, a `TIMESTAMP WITH TIME ZONE` in PostgreSQL. */
    private fun timestampParameter(at: Instant): Any = when (dialect) {
        JdbcDialect.Sqlite -> sqliteTimestamp.format(at.truncatedTo(ChronoUnit.MILLIS))
        JdbcDialect.PostgreSql -> at.truncatedTo(ChronoUnit.MILLIS).atOffset(ZoneOffset.UTC)
    }

    /** Reads what [timestampParameter] wrote or `CURRENT_TIMESTAMP` set; null for a value it cannot read. */
    private fun timestampOf(row: ResultSet, column: Int): Instant? = when (dialect) {
        JdbcDialect.Sqlite -> row.getString(column)?.let { text ->
            runCatching { LocalDateTime.parse(text.trim(), sqliteTimestampReader).toInstant(ZoneOffset.UTC) }.getOrNull()
        }
        JdbcDialect.PostgreSql -> row.getObject(column, OffsetDateTime::class.java)?.toInstant()
    }

    private fun approvalOf(runId: String, row: ResultSet): ApprovalRow {
        val approvalId = row.getString(1)
        return ApprovalRow(
            approvalId,
            approvalStateOf("approval '$approvalId' of run '$runId'", row.getString(2)),
            decodeApprovalPayload(runId, approvalId, row.getString(3)),
            row.getString(4),
            row.getString(5)?.let(Instant::parse),
            row.getString(6)?.let { decodeEditedArguments(runId, approvalId, it) },
        )
    }

    private fun ApprovalRow.toRecord(now: Instant): ApprovalRecord = ApprovalRecord(
        approvalId,
        payload.binding,
        payload.expiresAt,
        if (state == ApprovalState.Pending && !now.isBefore(payload.expiresAt)) ApprovalState.Expired else state,
        decidedBy,
        decidedAt,
    ).withEditedArguments(editedArguments)

    private fun requireRecordedVersion(expectedVersion: Long) {
        require(expectedVersion > RunSnapshot.NO_VERSION) {
            "expectedVersion must be a version returned by saveRun or a later change (1 or greater); got $expectedVersion. " +
                "Save the run first."
        }
    }

    /** Every try of a change was aborted for contention: the change was not applied, as for any stale version. */
    private fun contention(runId: String, expectedVersion: Long?, failure: SQLException): Nothing {
        val actual = transactions.readAfter(failure) { readRun(it, runId)?.version ?: RunSnapshot.NO_VERSION }
        throw ExecutionConflictException(runId, ExecutionConflictReason.StaleVersion, expectedVersion, actual)
            .apply { addSuppressed(failure) }
    }
}

private fun Connection.update(sql: String, vararg parameters: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.bind(parameters)
        statement.executeUpdate()
    }

private fun <T> Connection.query(sql: String, vararg parameters: Any?, read: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(parameters)
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(read(rows)) }
        }
    }

private fun java.sql.PreparedStatement.bind(parameters: Array<out Any?>) {
    parameters.forEachIndexed { index, value ->
        when (value) {
            null -> setNull(index + 1, Types.VARCHAR)
            is String -> setString(index + 1, value)
            is Long -> setLong(index + 1, value)
            is Int -> setInt(index + 1, value)
            is OffsetDateTime -> setObject(index + 1, value)
            else -> throw IllegalArgumentException("Unsupported SQL parameter type ${value::class}.")
        }
    }
}

private const val SCHEMA_COMPONENT = "execution"

/** Versions [JdbcExecutionStore.migrateSchema] moves to the current one. */
private val migrations: Map<Int, String> = mapOf(3 to "migrateSchema()")

/** Columns schema version 4 added to the approvals table, by name, with their type for the dialect's integer type. */
private val addedApprovalColumns: Map<String, (String) -> String> = linkedMapOf(
    "reference" to { _ -> "TEXT" },
    "edited_arguments" to { _ -> "TEXT" },
    "tenant" to { _ -> "TEXT" },
    "principal" to { _ -> "TEXT" },
    "expires_at" to { integer -> integer },
)

private val references = java.security.SecureRandom()

/** A new approval reference: 32 random bytes, base64url without padding, naming nothing about the approval. */
private fun newReference(): String {
    val bytes = ByteArray(32)
    references.nextBytes(bytes)
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

private val sqliteTimestamp: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC)

private val sqliteTimestampReader: DateTimeFormatter = DateTimeFormatterBuilder()
    .appendPattern("yyyy-MM-dd HH:mm:ss")
    .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
    .toFormatter()

private val prefixPattern = Regex("([A-Za-z_][A-Za-z0-9_]*\\.)?[A-Za-z_][A-Za-z0-9_]*")
