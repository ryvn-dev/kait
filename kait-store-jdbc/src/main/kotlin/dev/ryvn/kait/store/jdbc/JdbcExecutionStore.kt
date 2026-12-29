package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.StoredRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.UUID
import javax.sql.DataSource

/**
 * [ExecutionStore] in four SQL tables (`<prefix>runs`, `<prefix>steps`, `<prefix>approvals`, `<prefix>run_leases`),
 * three run record tables, two tables that belong to no run (`<prefix>run_configs`, `<prefix>limit_totals`) and a schema
 * marker (`<prefix>schema`) over plain JDBC. Each change is one transaction that first moves the run row's version with
 * `UPDATE ... WHERE version = ?`, so two connections or processes changing one run are serialized by the database and
 * the loser gets KAIT-E126; a transaction the database aborts for contention (PostgreSQL 40001 or 40P01, SQLite BUSY
 * or LOCKED) is run again after a short, growing, jittered wait, store SQL only, at most five times in all, and then
 * also ends in KAIT-E126. Any other failure of the database, a lost connection or a full disk say, is a
 * [StoreConnectionException] (KAIT-E143) with the driver's exception as its cause from every call that reads or changes
 * one run, and the runtime tries a call that records a step's outcome or a run event again; it is the driver's own
 * [SQLException] from the calls that name no run, from [withRunLease] and from the schema calls. A load is one
 * read transaction (repeatable read on PostgreSQL). Blocking calls run on [dispatcher] (default [Dispatchers.IO]), but
 * for the renewals of a run lease, which run on threads of their own so that a busy dispatcher does not stop them;
 * the store's time ([now]), which approval expiry and a started step's [StepRecord.Started.startedAt] are read at,
 * is [clock] when one is passed, and otherwise the database's: one `SELECT CURRENT_TIMESTAMP` on PostgreSQL, so every
 * process over one server reads the server's time, and `SELECT strftime('%Y-%m-%d %H:%M:%f', 'now')` on SQLite, which
 * is the clock of the host running the process. Call [createSchema] at start-up; an invalid [tablePrefix] throws
 * [IllegalArgumentException].
 *
 * Its run leases ([RunLeases]) live in `<prefix>run_leases`, one row per run id, and always read the database's time,
 * `clock_timestamp()` on PostgreSQL and the host's on SQLite, even when [clock] is passed. Every process over one
 * database sees the same leases. A change to a leased run locks its lease row first, then the run, step and approval
 * rows, and checks the lease again just before it commits; a renewal waits at most 10 seconds for a lock or a
 * statement on PostgreSQL. Give the data source a pool whose connection timeout is under 10 seconds, so that a
 * renewal is not stuck waiting for a connection.
 *
 * Its run records ([RunRecords]) live in `<prefix>run_record_heads` (one row per run: record id, next sequence,
 * coverage, sealed), `<prefix>run_record_events` (one row per event) and `<prefix>run_record_aliases` (the private
 * map from step ids, approval ids and call ids to the aliases a record shows). A change writes its event rows and moves
 * the head in its own transaction, locking the head last, so the change and its events commit or roll back together.
 * The rows stay as long as the run's rows do. At 100,000 events a record is full: a change that would record one more is
 * refused with [IllegalStateException], except the end of a started step and the finish, and a lease is taken or given
 * up without its event.
 *
 * A step's row keeps the tool, the idempotency key and the outcome of its call in columns beside its payload, filled in
 * the same statement from the `tool`, `idempotencyKey` and `outcome` the payload has; a key is stored as it is.
 *
 * A request to stop a run ([RunStops]) is in the columns `stop_request` and `stop_seen` of the run's row, written by a
 * statement of its own that leaves `version` and `updated_at` alone. A step's start reads them after it locked that row.
 *
 * What the calls of tools with a limit count ([limitTotal]) is one row for each key in `<prefix>limit_totals`: a step's start
 * holds it with `UPDATE ... WHERE used + held + amount <= max` in its own transaction, and the step's end moves or drops it
 * in the same way. A change locks these rows after the run, step and approval rows and before the head of the run
 * record, several of them in the order of their keys.
 *
 * With a `codec` ([StoredContentCodec]) what users and models wrote goes through it, to be encrypted say: the payloads of
 * runs, steps and approvals, a step's `output`, an approval's changed arguments and note, the request to stop and the
 * content of files. Ids, tools, idempotency keys, states, outcomes, tenant, principal, approver, expiry and the keys of
 * totals stay readable, and so do the run records and configurations. Rows of before are read as they are, but for a
 * note, a cut output or a file that itself looks encoded, which is KAIT-E259, as it is without a codec.
 * This version stores such content so that it is read back.
 *
 * Nothing is deleted by itself: call [deleteFinishedRuns] from a job of your own to remove old finished runs. It leaves
 * the totals; delete the rows of periods that are over yourself.
 */
@ExperimentalKaitApi
public class JdbcExecutionStore @JvmOverloads public constructor(
    private val dataSource: DataSource,
    /** SQL dialect of the database behind the data source. */
    public val dialect: JdbcDialect,
    /** Prefix of the table names, optionally schema-qualified, letters, digits and underscores only; default `kait_`. */
    public val tablePrefix: String = "kait_",
    private val clock: Clock? = null,
    internal val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * What stored content goes through, to be encrypted say. Give every process on these tables the same one, before the
     * first of them writes with it; null and the constructor without this parameter write content as it is.
     */
    codec: StoredContentCodec?,
) : RunLeases, RunRecords, RunStops, FileStoreProvider {

    /** A store that writes content as it is; pass `codec` to have it encrypted. */
    @JvmOverloads
    public constructor(
        dataSource: DataSource,
        dialect: JdbcDialect,
        tablePrefix: String = "kait_",
        clock: Clock? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(dataSource, dialect, tablePrefix, clock, dispatcher, null)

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

    /** A finished run old enough to delete: [changedAt] as its column holds it, and the state of a child run. */
    private class FinishedRow(val runId: String, val changedAt: Any, val childPayload: String?)

    /** A step whose columns [stored] leaves open, and what they are when [found] is read from its payload. */
    private class UnfilledStep(val runId: String, val step: StepKey, val stored: StepColumns, val found: StepColumns)

    private class LeaseRow(
        val leased: Boolean,
        val created: Boolean,
        val epoch: Long,
        val nonce: String?,
        val untilMs: Long,
        val lastMs: Long,
    )

    private class ApprovalRow(
        val approvalId: String,
        val state: ApprovalState,
        val payload: StoredApprovalPayload,
        val decidedBy: String?,
        val decidedAt: Instant?,
        val editedArguments: () -> JsonObject?,
        val note: () -> String?,
    )

    private val runs = "${tablePrefix}runs"
    private val steps = "${tablePrefix}steps"
    private val approvals = "${tablePrefix}approvals"
    private val marker = "${tablePrefix}schema"
    private val leases = "${tablePrefix}run_leases"
    private val configs = "${tablePrefix}run_configs"
    private val totals = "${tablePrefix}limit_totals"
    private val content = StoredContent(codec) { tablePrefix + it.table }
    internal val transactions = JdbcTransactions(dataSource, dialect)
    private val fileTables = FileTables(tablePrefix, dialect, transactions)

    /** The [JdbcFileStore] over this store's data source, dialect and prefix, whose tables [createSchema] makes. */
    override val fileStore: FileStore by lazy { JdbcFileStore(dataSource, dialect, tablePrefix, dispatcher = dispatcher, codec = codec) }
    private val records = RunRecordTables(tablePrefix, dialect, if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT")
    private val fillStepSql = "UPDATE $steps SET tool = ?, idempotency_key = ?, outcome = ? WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val columns = records.columns + mapOf(
        runs to listOf("run_id", "version", "status", "payload", "updated_at", "stop_request", "stop_seen"),
        steps to listOf(
            "run_id", "step_id", "step_version", "state", "run_version", "payload", "updated_at", "start_epoch", "tool", "idempotency_key",
            "outcome", "output",
        ),
        approvals to listOf("run_id", "approval_id", "state", "run_version", "payload", "decided_by", "decided_at", "updated_at") +
            addedApprovalColumns.keys + "note",
        marker to listOf("name", "version"),
        leases to listOf("run_id", "mode", "created", "epoch", "nonce", "until_ms", "last_ms"),
        configs to listOf("config_id", "payload", "created_ms"),
        totals to listOf("limit_key", "used", "held"),
    )

    internal var leaseTiming: LeaseTiming = LeaseTiming()

    /** The tables of this store as the database names them, once [createSchema] saw them; null until then and where it cannot say. */
    @Volatile
    private var ownTables: String? = null

    /** How many steps [migrateSchema] reads at a time. */
    internal var fillPage: Int = 100

    private val createTables: List<String>

    private val createMarker: String

    private val afterTables: List<String>

    private val approvalIndexes: List<String>

    private val migrationFromVersion3: List<String>

    /** What [migrateSchema] runs on version 4 tables, in order, with its checks in between; shown in docs/stores.md. */
    internal val migrationFromVersion4: List<String>

    /**
     * What [migrateSchema] runs on version 5 tables, in order, with its checks in between; the head insert runs once
     * per stored run. Shown in docs/stores.md.
     */
    internal val migrationFromVersion5: List<String>

    /**
     * What [migrateSchema] runs on version 6 tables, in order, with its checks in between; the step update runs once
     * per stored step. Shown in docs/stores.md.
     */
    internal val migrationFromVersion6: List<String>

    private val stepKeyIndex: String

    private val lockForMigrationSql: String

    /**
     * Statements in [dialect], in order, for everything [createSchema] makes: `CREATE TABLE IF NOT EXISTS` for the
     * tables and the schema marker, `CREATE INDEX IF NOT EXISTS`, the marker rows, and last the two tables of a
     * [JdbcFileStore] under this prefix with their marker row. Run them with your migration tool, and still call
     * [createSchema] at start-up: it creates nothing that exists and checks the tables.
     */
    public val schema: List<String>

    init {
        val integer = if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT"
        val timestamp = if (dialect == JdbcDialect.Sqlite) "TEXT" else "TIMESTAMP WITH TIME ZONE"
        val schemaName = tablePrefix.substringBeforeLast('.', "")
        val baseName = tablePrefix.substringAfterLast('.')
        fun index(name: String, table: String, columns: String, unique: Boolean = false, where: String? = null): String {
            val create = if (unique) "CREATE UNIQUE INDEX IF NOT EXISTS" else "CREATE INDEX IF NOT EXISTS"
            val rows = if (where == null) "" else " WHERE $where"
            return if (dialect == JdbcDialect.Sqlite) {
                "$create ${if (schemaName.isEmpty()) "" else "$schemaName."}$baseName$name ON $baseName$table ($columns)$rows"
            } else {
                "$create $baseName$name ON $tablePrefix$table ($columns)$rows"
            }
        }
        val unfinishedIndex = index("runs_unfinished", "runs", "run_id", where = UNFINISHED)
        stepKeyIndex = index("steps_by_key", "steps", "idempotency_key", where = INDEXED_KEY)
        createMarker = """
            CREATE TABLE IF NOT EXISTS $marker (
                name TEXT NOT NULL PRIMARY KEY,
                version INTEGER NOT NULL
            )
        """.trimIndent()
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
                updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                stop_request TEXT,
                stop_seen TEXT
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
                start_epoch $integer,
                tool TEXT,
                idempotency_key TEXT,
                outcome TEXT,
                output TEXT,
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
                note TEXT,
                PRIMARY KEY (run_id, approval_id)
            )
            """.trimIndent(),
            createMarker,
            createLeases(integer, ifNotExists = true),
        ) + records.createTables + createUnowned(integer, ifNotExists = true)
        afterTables = listOf(unfinishedIndex) + approvalIndexes + stepKeyIndex +
            listOf(READS_COMPONENT to EXECUTION_READS_VERSION, SCHEMA_COMPONENT to EXECUTION_SCHEMA_VERSION).map { (name, version) ->
                "INSERT INTO $marker (name, version) VALUES ('$name', $version) ON CONFLICT (name) DO NOTHING"
            }
        // Everything createSchema makes: the two file tables too, without their own statement for the marker table.
        schema = createTables + afterTables + fileTables.schema.drop(1)
        migrationFromVersion3 = addedApprovalColumns.map { (name, type) -> "ALTER TABLE $approvals ADD COLUMN $name ${type(integer)}" }
        lockForMigrationSql = when (dialect) {
            JdbcDialect.PostgreSql -> "LOCK TABLE $runs, $steps, $approvals, $marker IN ACCESS EXCLUSIVE MODE"
            JdbcDialect.Sqlite -> "UPDATE $marker SET version = version WHERE name = '$SCHEMA_COMPONENT'"
        }
        migrationFromVersion4 = listOf(
            lockForMigrationSql,
            "ALTER TABLE $steps ADD COLUMN start_epoch $integer",
            createLeases(integer, ifNotExists = false),
            "INSERT INTO $leases (run_id, mode, created, epoch, nonce, until_ms, last_ms) " +
                "SELECT run_id, '$MODE_LEGACY', 1, 0, NULL, 0, 0 FROM $runs",
            "UPDATE $marker SET version = 5 WHERE name = '$SCHEMA_COMPONENT' AND version = 4",
        )
        migrationFromVersion5 = listOf(lockForMigrationSql) + records.createForMigration + listOf(
            records.insertLegacyHeadSql,
            "UPDATE $marker SET version = 6 WHERE name = '$SCHEMA_COMPONENT' AND version = 5",
        )
        val added = listOf(
            runs to "stop_request", runs to "stop_seen", steps to "tool", steps to "idempotency_key", steps to "outcome", steps to "output",
            approvals to "note",
        )
        migrationFromVersion6 = listOf(
            when (dialect) {
                JdbcDialect.PostgreSql -> "LOCK TABLE $runs, $steps, $approvals, $marker, ${records.heads} IN ACCESS EXCLUSIVE MODE"
                JdbcDialect.Sqlite -> lockForMigrationSql
            },
        ) + added.map { (table, column) -> "ALTER TABLE $table ADD COLUMN $column TEXT" } + records.addColumns +
            createUnowned(integer, ifNotExists = false) + fillStepSql + stepKeyIndex + listOf(
                "INSERT INTO $marker (name, version) VALUES ('$READS_COMPONENT', $EXECUTION_READS_VERSION) " +
                    "ON CONFLICT (name) DO UPDATE SET version = excluded.version",
                "UPDATE $marker SET version = 7 WHERE name = '$SCHEMA_COMPONENT' AND version = 6",
            )
    }

    /** The tables whose rows belong to no run, so that deleting a run leaves them. */
    private fun createUnowned(integer: String, ifNotExists: Boolean): List<String> {
        val create = if (ifNotExists) "CREATE TABLE IF NOT EXISTS" else "CREATE TABLE"
        return listOf(
            """
            $create $configs (
                config_id TEXT NOT NULL PRIMARY KEY,
                payload TEXT NOT NULL,
                created_ms $integer NOT NULL
            )
            """.trimIndent(),
            """
            $create $totals (
                limit_key TEXT NOT NULL PRIMARY KEY,
                used $integer NOT NULL,
                held $integer NOT NULL,
                CHECK (used >= 0 AND held >= 0)
            )
            """.trimIndent(),
        )
    }

    private fun createLeases(integer: String, ifNotExists: Boolean): String =
        """
        CREATE TABLE ${if (ifNotExists) "IF NOT EXISTS " else ""}$leases (
            run_id TEXT NOT NULL PRIMARY KEY,
            mode TEXT NOT NULL,
            created INTEGER NOT NULL,
            epoch $integer NOT NULL,
            nonce TEXT,
            until_ms $integer NOT NULL,
            last_ms $integer NOT NULL
        )
        """.trimIndent()

    private val currentTimeSql = when (dialect) {
        JdbcDialect.Sqlite -> "SELECT strftime('%Y-%m-%d %H:%M:%f', 'now')"
        JdbcDialect.PostgreSql -> "SELECT CURRENT_TIMESTAMP"
    }

    private val selectRunSql = "SELECT version, status, payload FROM $runs WHERE run_id = ?"
    private val selectStatusSql = "SELECT status, version FROM $runs WHERE run_id = ?"
    private val selectConfigSql = "SELECT payload FROM $configs WHERE config_id = ?"
    private val insertConfigSql =
        "INSERT INTO $configs (config_id, payload, created_ms) VALUES (?, ?, ?) ON CONFLICT (config_id) DO NOTHING"
    private val selectRunStatusesSql = "SELECT run_id, status FROM $runs"
    private val selectApprovalStateSql = "SELECT state FROM $approvals WHERE run_id = ? AND approval_id = ?"
    private val countStartedStepsSql = "SELECT count(*) FROM $steps WHERE run_id = ? AND state = '$STEP_STARTED'"
    private val selectLeaseStateSql = "SELECT nonce, until_ms, last_ms FROM $leases WHERE run_id = ?"
    internal val listFirstSql =
        "SELECT run_id, version, status, payload FROM $runs WHERE $UNFINISHED ORDER BY run_id LIMIT ?"
    internal val listAfterSql =
        "SELECT run_id, version, status, payload FROM $runs WHERE $UNFINISHED AND run_id > ? " +
            "ORDER BY run_id LIMIT ?"
    private val insertRunSql =
        "INSERT INTO $runs (run_id, version, status, payload, updated_at) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP) " +
            "ON CONFLICT (run_id) DO NOTHING"
    private val updateRunSql =
        "UPDATE $runs SET version = ?, status = ?, payload = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND version = ? AND status <> '$RUN_FINISHED'"
    private val lockRunSql = "UPDATE $runs SET stop_seen = stop_seen WHERE run_id = ?"
    private val selectStopSql = "SELECT stop_request, stop_seen, status, version FROM $runs WHERE run_id = ?"
    private val requestStopSql = "UPDATE $runs SET stop_request = ?, stop_seen = ? WHERE run_id = ?"
    private val seenStopSql = "UPDATE $runs SET stop_seen = ? WHERE run_id = ?"
    private val bumpRunSql =
        "UPDATE $runs SET version = ?, updated_at = CURRENT_TIMESTAMP WHERE run_id = ? AND version = ? AND status <> '$RUN_FINISHED'"
    private val selectStepsSql =
        "SELECT step_id, step_version, state, run_version, payload, updated_at FROM $steps WHERE run_id = ? ORDER BY run_version"
    private val selectStepSql =
        "SELECT step_id, step_version, state, run_version, payload, updated_at, start_epoch FROM $steps " +
            "WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val insertStepSql =
        "INSERT INTO $steps (run_id, step_id, step_version, state, run_version, payload, tool, idempotency_key, outcome, output, updated_at, start_epoch) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    private val updateStepSql =
        "UPDATE $steps SET state = ?, run_version = ?, payload = ?, tool = ?, idempotency_key = ?, outcome = ?, output = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val selectOutputSql = "SELECT output FROM $steps WHERE run_id = ? AND step_id = ? AND step_version = ?"
    private val selectTotalSql = "SELECT used, held FROM $totals WHERE limit_key = ?"
    private val insertTotalSql = "INSERT INTO $totals (limit_key, used, held) VALUES (?, 0, 0) ON CONFLICT (limit_key) DO NOTHING"
    private val holdTotalSql = "UPDATE $totals SET held = held + ? WHERE limit_key = ? AND used + held + ? <= ?"
    private val settleTotalSql = "UPDATE $totals SET used = used + ?, held = CASE WHEN held >= ? THEN held - ? ELSE 0 END WHERE limit_key = ?"
    private val addTotalSql = "UPDATE $totals SET used = CASE WHEN used > ? THEN $LARGEST_TOTAL ELSE used + ? END WHERE limit_key = ?"
    private val selectStartedPayloadsSql = "SELECT payload, step_id, step_version FROM $steps WHERE run_id = ? AND state = '$STEP_STARTED'"
    private val selectApprovalsSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments, note FROM $approvals WHERE run_id = ? " +
            "ORDER BY run_version, approval_id"
    private val selectApprovalSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments, note FROM $approvals WHERE run_id = ? AND approval_id = ?"
    private val insertApprovalSql =
        "INSERT INTO $approvals (run_id, approval_id, state, run_version, payload, updated_at, reference, tenant, principal, expires_at) " +
            "VALUES (?, ?, 'pending', ?, ?, CURRENT_TIMESTAMP, ?, ?, ?, ?) " +
            "ON CONFLICT (run_id, approval_id) DO NOTHING"
    private val selectApprovalPayloadsSql = "SELECT run_id, approval_id, payload FROM $approvals"
    private val selectReferenceSql = "SELECT reference FROM $approvals WHERE run_id = ? AND approval_id = ?"
    private val selectApprovalByReferenceSql =
        "SELECT approval_id, state, payload, decided_by, decided_at, edited_arguments, note, run_id FROM $approvals WHERE reference = ?"
    private val fillApprovalSql =
        "UPDATE $approvals SET reference = ?, tenant = ?, principal = ?, expires_at = ? WHERE run_id = ? AND approval_id = ?"
    private fun unfilledStepsSql(after: String) =
        "SELECT run_id, step_id, step_version, state, run_version, payload, tool, idempotency_key, outcome FROM $steps " +
            "WHERE (tool IS NULL OR idempotency_key IS NULL OR (outcome IS NULL AND state <> '$STEP_STARTED'))$after " +
            "ORDER BY run_id, step_id, step_version LIMIT ?"
    private val unfilledStepsFirstSql = unfilledStepsSql("")
    private val unfilledStepsAfterSql = unfilledStepsSql(" AND (run_id, step_id, step_version) > (?, ?, ?)")
    private val countStepColumnsSql = "SELECT count(tool), count(idempotency_key), count(outcome) FROM $steps"
    private val moveMarkerSql = "UPDATE $marker SET version = ? WHERE name = '$SCHEMA_COMPONENT' AND version = ?"
    private val leaseTimeSql = when (dialect) {
        JdbcDialect.Sqlite -> "SELECT strftime('%Y-%m-%d %H:%M:%f', 'now')"
        JdbcDialect.PostgreSql -> "SELECT clock_timestamp()"
    }
    private val reserveLeaseSql =
        "INSERT INTO $leases (run_id, mode, created, epoch, nonce, until_ms, last_ms) " +
            "VALUES (?, '$MODE_LEASED', 0, 0, NULL, 0, 0) ON CONFLICT (run_id) DO NOTHING"
    private val insertLegacyModeSql =
        "INSERT INTO $leases (run_id, mode, created, epoch, nonce, until_ms, last_ms) " +
            "VALUES (?, '$MODE_LEGACY', 1, 0, NULL, 0, 0) ON CONFLICT (run_id) DO NOTHING"
    private val selectLeaseSql =
        "SELECT mode, created, epoch, nonce, until_ms, last_ms FROM $leases WHERE run_id = ?" +
            if (dialect == JdbcDialect.PostgreSql) " FOR UPDATE" else ""
    private val lockLeaseSql = "UPDATE $leases SET last_ms = last_ms WHERE run_id = ?"
    private val grantLeaseSql = "UPDATE $leases SET epoch = ?, nonce = ?, until_ms = ?, last_ms = ? WHERE run_id = ?"
    private val renewLeaseSql = "UPDATE $leases SET until_ms = ?, last_ms = ? WHERE run_id = ? AND nonce = ? AND epoch = ?"
    private val observeLeaseSql = "UPDATE $leases SET last_ms = ? WHERE run_id = ? AND last_ms < ?"
    private val releaseLeaseSql = "UPDATE $leases SET nonce = NULL WHERE run_id = ? AND nonce = ? AND epoch = ?"
    private val markCreatedSql = "UPDATE $leases SET created = 1 WHERE run_id = ?"
    private fun finishedSql(after: String) =
        "SELECT run_id, updated_at, CASE WHEN run_id LIKE '$CHILD_RUN_PREFIX%' THEN payload END FROM $runs " +
            "WHERE status = '$RUN_FINISHED' AND updated_at < ?$after ORDER BY updated_at, run_id LIMIT ?"
    private val finishedFirstSql = finishedSql("")
    private val finishedAfterSql = finishedSql(" AND (updated_at, run_id) > (?, ?)")
    private val deleteFinishedSql = "DELETE FROM $runs WHERE run_id = ? AND status = '$RUN_FINISHED' AND updated_at < ?"
    private val deleteStepsSql = "DELETE FROM $steps WHERE run_id = ?"
    private val deleteApprovalsSql = "DELETE FROM $approvals WHERE run_id = ?"
    private val deleteLeaseSql = "DELETE FROM $leases WHERE run_id = ?"
    private val countRunsSql = "SELECT count(*) FROM $runs"
    private val countLeasesSql = "SELECT count(*) FROM $leases"
    private val selectRunForDecisionSql =
        "SELECT status, version FROM $runs WHERE run_id = ?" + if (dialect == JdbcDialect.PostgreSql) " FOR SHARE" else ""
    private val decideApprovalSql =
        "UPDATE $approvals SET state = ?, decided_by = ?, decided_at = ?, edited_arguments = ?, note = ?, updated_at = CURRENT_TIMESTAMP " +
            "WHERE run_id = ? AND approval_id = ? AND state = 'pending'"
    private val expireApprovalSql =
        "UPDATE $approvals SET state = 'expired', decided_by = NULL, decided_at = NULL, edited_arguments = NULL, note = NULL, " +
            "updated_at = CURRENT_TIMESTAMP WHERE run_id = ? AND approval_id = ?"
    private val expirePendingSql = "$expireApprovalSql AND state = 'pending'"

    /**
     * Runs [schema] in one transaction, creating nothing that exists, and checks the tables: a table without the
     * columns this version writes, or a schema marker with an earlier version, throws [KaitConfigurationException]
     * KAIT-E217 and nothing is created. Tables a later version made are used as they are when their marker says that
     * this version may, in its row `execution_reads`, and refused the same way otherwise. Other failures throw the
     * driver's [SQLException]. In the same transaction it makes the two tables of a [JdbcFileStore] under this prefix
     * when they are missing, unless a later version made the tables; [schema] ends with their statements.
     */
    public suspend fun createSchema() {
        withContext(dispatcher) {
            ownTables = transactions.run { connection ->
                createSchemaOn(connection)
                tablesSeenBy(connection)
            }
        }
    }

    /** [createSchema] for Java and for other code that blocks: the thread that calls waits until the tables are there. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun createSchemaBlocking(): Unit = runBlocking { createSchema() }

    /** [migrateSchema] for Java and for other code that blocks: the thread that calls waits until the tables are moved. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun migrateSchemaBlocking(): Unit = runBlocking { migrateSchema() }

    /** [deleteFinishedRuns] for Java and for other code that blocks: the thread that calls waits until the runs are gone. */
    @Throws(SQLException::class, InterruptedException::class)
    public fun deleteFinishedRunsBlocking(before: Instant, limit: Int): Int = runBlocking { deleteFinishedRuns(before, limit) }

    private fun createSchemaOn(connection: Connection) {
        transactions.lockForWriting(connection, marker)
        connection.createStatement().use { statement -> statement.execute(createMarker) }
        if (transactions.recordedVersion(connection, marker, SCHEMA_COMPONENT) != null) {
            val recorded = usableVersion(connection)
            transactions.checkTables(connection, columns)
            if (recorded > EXECUTION_SCHEMA_VERSION) return
        }
        connection.createStatement().use { statement -> createTables.forEach { statement.execute(it) } }
        transactions.checkTables(connection, columns)
        connection.createStatement().use { statement -> afterTables.forEach { statement.execute(it) } }
        usableVersion(connection)
        fileTables.create(connection)
    }

    /**
     * Which tables [connection] sees under this store's names: the database and the number of the runs table on PostgreSQL, the
     * file on SQLite. Null when there is no such table on PostgreSQL, and for a SQLite database in memory.
     */
    private fun tablesSeenBy(connection: Connection): String? = when (dialect) {
        JdbcDialect.PostgreSql -> connection.query("SELECT current_database(), CAST(to_regclass(?) AS oid)", runs) { row ->
            row.getString(2)?.let { "${row.getString(1)}/$it" }
        }.single()
        JdbcDialect.Sqlite -> connection.query("PRAGMA database_list") { it.getString(2) to it.getString(3) }
            .firstOrNull { it.first == tablePrefix.substringBeforeLast('.', "main") }?.second?.ifEmpty { null }
    }

    /** Throws KAIT-E257 when [connection] sees no tables of this store, or others than its own as far as it knows them. */
    internal fun requireOwnTables(connection: Connection) {
        val seen = tablesSeenBy(connection)
        // On SQLite the first write says so.
        if (seen == null && dialect == JdbcDialect.PostgreSql) throw noTablesThere(null)
        val own = ownTables
        if (seen == null || own == null || seen == own) return
        // They may have been made again since, as after a restore.
        val now = transactions.readOnOwn(::tablesSeenBy) ?: own
        ownTables = now
        if (seen != now) throw otherTablesThere()
    }

    /** KAIT-E257 for a connection to a database, or a schema of it, without the tables of this store. */
    internal fun noTablesThere(cause: SQLException?): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E257",
        "There is no table $runs where the step was to be recorded, so nothing ran. The record goes in the same transaction as " +
            "your change, so your tables and the store's have to be in one database. Call createSchema() on the store at start-up, " +
            "and pass a connection of the DataSource the store has.",
        cause,
    )

    private fun otherTablesThere(): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E257",
        "The connection is to another database, or another schema of it, than the store's: it has tables of the same names, and " +
            "they are not the ones this store reads. Nothing ran. Pass a connection of the DataSource the store has. If your tables " +
            "are in the other database, make a store on its DataSource, call createSchema() on it, and use that one for these steps.",
    )

    /** The version the tables record, which is this one or a later one that lets this one use them; else KAIT-E217. */
    private fun usableVersion(connection: Connection): Long {
        val recorded = transactions.recordedVersion(connection, marker, SCHEMA_COMPONENT)
        if (recorded == null || recorded < EXECUTION_SCHEMA_VERSION) {
            throw transactions.markerRefused(marker, recorded, EXECUTION_SCHEMA_VERSION, "the execution tables", migrations)
        }
        val reads = transactions.recordedVersion(connection, marker, READS_COMPONENT)
        if (reads != null && reads <= EXECUTION_SCHEMA_VERSION) return recorded
        val problem = if (reads == null) {
            "has no row '$READS_COMPONENT', which says which versions may use them. The row was deleted or the tables were made by hand: put " +
                "it back with the value the version that made the tables writes"
        } else {
            "says that only version $reads or later may use them. Use the kait-store-jdbc version that made or migrated them"
        }
        throw KaitConfigurationException(
            "KAIT-E217",
            "Table $marker records schema version $recorded for the execution tables and $problem, or pass another table prefix so " +
                "that new tables are created. This version of kait-store-jdbc reads and writes schema version " +
                "$EXECUTION_SCHEMA_VERSION, and nothing was changed.",
        )
    }

    /**
     * Moves tables of schema version 3, 4, 5 or 6 to version 7 in one transaction under an exclusive lock, keeping every
     * row. From version 3 it adds the approval columns version 4 lists approvals by and
     * resolves references with, fills them for the approvals already stored, each with a new reference, and creates
     * their indexes. From version 4 it adds the step column that records the lease a step was started under, creates
     * `<prefix>run_leases` and gives every stored run a row there that marks it as created outside any lease, so it
     * keeps its behaviour and is never leased; it checks that every run got one, and records version 5. From version
     * 5 it creates the three run record tables and gives every stored run a record head with a new record id, no
     * events and coverage `legacyPrefixMissing`, sealed when the run finished; it invents no event for what happened
     * before, checks that every run got a head, and records version 6. From version 6 it adds columns and two tables,
     * fills the tool, the idempotency key and the outcome of every stored step from the step's own payload, checks that
     * each one got them, and records version 7 last. The lock is held while it reads every step.
     *
     * Call it once, from one process, before [createSchema], which refuses older tables until then, and with every
     * writer stopped. Only at version 6 may processes of the version that made the tables go on: they wait for the lock,
     * and leave the new columns of the steps they write empty. Call it again when the last of them has ended: at version
     * 7 it fills the columns that are empty and changes nothing else. Tables a later version made are checked, not
     * changed. Tables of any other version, or without a schema marker, throw [KaitConfigurationException] KAIT-E217 and
     * nothing is changed. Other failures throw the driver's [SQLException], and nothing is changed either. Last, unless a later version
     * made the tables, it makes the two tables of a [JdbcFileStore] under this prefix when they are missing.
     */
    public suspend fun migrateSchema() {
        withContext(dispatcher) {
            transactions.run { connection ->
                transactions.lockForWriting(connection, marker)
                if (!transactions.tableExists(connection, marker) || !transactions.tableExists(connection, runs)) {
                    throw notMigrated(null)
                }
                connection.createStatement().use { it.execute(lockForMigrationSql) }
                val recorded = transactions.recordedVersion(connection, marker, SCHEMA_COMPONENT)
                when {
                    recorded == null || recorded < 3L -> throw notMigrated(recorded)
                    recorded < EXECUTION_SCHEMA_VERSION -> {
                        if (recorded == 3L) migrateFrom3(connection)
                        if (recorded <= 4L) migrateFrom4(connection)
                        if (recorded <= 5L) migrateFrom5(connection)
                        migrateFrom6(connection)
                        transactions.checkTables(connection, columns)
                    }
                    else -> {
                        usableVersion(connection)
                        transactions.checkTables(connection, columns)
                        if (recorded == EXECUTION_SCHEMA_VERSION.toLong()) fillSteps(connection)
                    }
                }
                // Tables a later version made are checked, not changed: their file tables are that version's to make.
                if (recorded <= EXECUTION_SCHEMA_VERSION) fileTables.create(connection)
            }
        }
    }

    private fun migrateFrom3(connection: Connection) {
        connection.createStatement().use { statement -> migrationFromVersion3.forEach { statement.execute(it) } }
        val stored = connection.query(selectApprovalPayloadsSql) { row ->
            Triple(row.getString(1), row.getString(2), row.getString(3))
        }
        stored.forEach { (runId, approvalId, payload) ->
            val approval = readApprovalPayload(runId, approvalId, payload)
            connection.update(
                fillApprovalSql, newReference(), approval.binding.tenant, approval.binding.principal,
                approval.expiresAt.toEpochMilli(), runId, approvalId,
            )
        }
        connection.createStatement().use { statement -> approvalIndexes.forEach { statement.execute(it) } }
        if (connection.update(moveMarkerSql, 4, 3) != 1) throw notMigrated(3)
    }

    private fun migrateFrom4(connection: Connection) {
        refuseTablesOfOthers(connection, setOf(leases), version = 4)
        connection.createStatement().use { statement -> migrationFromVersion4.subList(1, 4).forEach { statement.execute(it) } }
        val runCount = connection.query(countRunsSql) { it.getLong(1) }.single()
        val leaseCount = connection.query(countLeasesSql) { it.getLong(1) }.single()
        if (runCount != leaseCount) {
            throw KaitConfigurationException(
                "KAIT-E217",
                "Table $leases received $leaseCount rows for $runCount runs while moving the execution tables to " +
                    "schema version $EXECUTION_SCHEMA_VERSION, so nothing was changed. Check that no process writes the " +
                    "tables and call migrateSchema again.",
            )
        }
        if (connection.update(migrationFromVersion4.last()) != 1) throw notMigrated(4)
    }

    private fun migrateFrom5(connection: Connection) {
        refuseTablesOfOthers(connection, records.columns.keys, version = 5)
        connection.createStatement().use { statement -> records.createForMigration.forEach { statement.execute(it) } }
        connection.query(selectRunStatusesSql) { it.getString(1) to it.getString(2) }.forEach { (runId, status) ->
            connection.update(records.insertLegacyHeadSql, runId, java.util.UUID.randomUUID().toString(), if (status == RUN_FINISHED) 1 else 0)
        }
        val runCount = connection.query(countRunsSql) { it.getLong(1) }.single()
        val headCount = connection.query(records.countHeadsSql) { it.getLong(1) }.single()
        if (runCount != headCount) {
            throw KaitConfigurationException(
                "KAIT-E217",
                "Table ${records.heads} received $headCount rows for $runCount runs while moving the execution tables " +
                    "to schema version $EXECUTION_SCHEMA_VERSION, so nothing was changed. Check that no process writes " +
                    "the tables and call migrateSchema again.",
            )
        }
        if (connection.update(migrationFromVersion5.last()) != 1) throw notMigrated(5)
    }

    private fun migrateFrom6(connection: Connection) {
        refuseTablesOfOthers(connection, setOf(configs, totals), version = 6)
        val (before, after) = migrationFromVersion6.let { it.take(it.indexOf(fillStepSql)) to it.drop(it.indexOf(fillStepSql) + 1) }
        connection.createStatement().use { statement -> before.forEach { statement.execute(it) } }
        fillSteps(connection)
        connection.createStatement().use { statement -> after.dropLast(1).forEach { statement.execute(it) } }
        if (connection.update(after.last()) != 1) throw notMigrated(6)
    }

    /** Refuses [tables] that are there already at schema version [version], which has none of them. */
    private fun refuseTablesOfOthers(connection: Connection, tables: Set<String>, version: Int) {
        val table = tables.firstOrNull { transactions.tableExists(connection, it) } ?: return
        throw KaitConfigurationException(
            "KAIT-E217",
            "Table $table already exists, but $marker records schema version $version for the execution tables, so " +
                "nothing was changed: its rows were not written by this migration. Drop the table if nothing uses " +
                "it and call migrateSchema again, or pass another table prefix.",
        )
    }

    /**
     * Fills the empty columns of every step from its payload, [fillPage] steps at a time along the primary key, under
     * the lock [migrateSchema] holds, and checks that each step it filled has them.
     */
    private fun fillSteps(connection: Connection) {
        val expected = countStepColumns(connection)
        var page = connection.query(unfilledStepsFirstSql, fillPage, read = ::unfilledStep)
        while (page.isNotEmpty()) {
            val open = page.filter { it.stored != it.found }
            open.forEach { row ->
                if (row.stored.tool == null && row.found.tool != null) expected[0]++
                if (row.stored.idempotencyKey == null && row.found.idempotencyKey != null) expected[1]++
                if (row.stored.outcome == null && row.found.outcome != null) expected[2]++
            }
            connection.updateEach(
                fillStepSql,
                open.map { row ->
                    listOf(row.found.tool, row.found.idempotencyKey, row.found.outcome, row.runId, row.step.id, row.step.version)
                },
            )
            val last = page.last()
            page = if (page.size < fillPage) {
                emptyList()
            } else {
                connection.query(unfilledStepsAfterSql, last.runId, last.step.id, last.step.version, fillPage, read = ::unfilledStep)
            }
        }
        val filled = countStepColumns(connection)
        if (filled != expected) {
            throw KaitConfigurationException(
                "KAIT-E217",
                "Table $steps has $filled steps with a tool, an idempotency key and an outcome where its payloads name $expected, " +
                    "so nothing was changed. Check that no process writes the tables and call migrateSchema again.",
            )
        }
    }

    /** A step as [unfilledStepsFirstSql] reads it; a column that is filled keeps what it holds. */
    private fun unfilledStep(row: ResultSet): UnfilledStep {
        val runId = row.getString(1)
        val step = StepKey(row.getString(2), row.getInt(3))
        val payload = content.decode(row.getString(6), stepPlace(runId, step, "payload"))
        val read = stepColumns(decodeStepRecord(steps, runId, step, row.getString(4), row.getLong(5), payload))
        val stored = StepColumns(row.getString(7), row.getString(8), row.getString(9))
        val found = StepColumns(stored.tool ?: read.tool, stored.idempotencyKey ?: read.idempotencyKey, stored.outcome ?: read.outcome)
        return UnfilledStep(runId, step, stored, found)
    }

    /** How many steps have a tool, an idempotency key and an outcome. */
    private fun countStepColumns(connection: Connection): MutableList<Long> =
        connection.query(countStepColumnsSql) { row -> mutableListOf(row.getLong(1), row.getLong(2), row.getLong(3)) }.single()

    private fun notMigrated(recorded: Long?): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E217",
        if (recorded == null) {
            "migrateSchema found no schema marker row for the execution tables in $marker, so nothing was changed. " +
                "Call createSchema to create the tables, or pass the table prefix they were created with."
        } else {
            "Table $marker records schema version $recorded for the execution tables; migrateSchema moves version 3, " +
                "4, 5 and 6 tables to version $EXECUTION_SCHEMA_VERSION only, and nothing was changed. Use the " +
                "kait-store-jdbc version that wrote these tables, or pass another table name or prefix so that new " +
                "tables are created."
        },
    )

    override suspend fun loadRun(runId: String): StoredRun? {
        return withContext(dispatcher) {
            transactions.run(consistentRead = true, failed = readFailed(runId)) { connection -> storedOn(connection, runId) }?.invoke()
        }
    }

    /** The run [runId] with its steps and approvals, read now and decoded by the call; null when there is none. */
    private fun storedOn(connection: Connection, runId: String): (() -> StoredRun)? {
        val run = readRun(connection, runId) ?: return null
        val now = timeOn(connection)
        val stepRecords = connection.query(selectStepsSql, runId) { row -> stepOf(runId, row) }
        val approvalRecords = connection.query(selectApprovalsSql, runId) { row -> approvalOf(runId, row) }
        return {
            StoredRun(
                RunSnapshot(runId, run.status, readRunPayload(runId, run.payload), run.version),
                stepRecords.map { it() },
                approvalRecords.map { it().toRecord(now) },
            )
        }
    }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> {
        require(limit > 0) { "limit must be positive; got $limit." }
        return withContext(dispatcher) {
            transactions.run { connection ->
                if (afterRunId == null) connection.query(listFirstSql, limit, read = ::snapshotOf)
                else connection.query(listAfterSql, afterRunId, limit, read = ::snapshotOf)
            }.map { it() }
        }
    }

    /** The run of a row that holds its id, version, status and payload; read now and decoded by the call, once the connection is given back. */
    private fun snapshotOf(row: ResultSet): () -> RunSnapshot {
        val runId = row.getString(1)
        val version = row.getLong(2)
        val status = row.getString(3)
        val payload = row.getString(4)
        return { RunSnapshot(runId, runStatusOf(runs, runId, status), readRunPayload(runId, payload), version) }
    }

    override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> {
        require(limit > 0) { "limit must be positive; got $limit." }
        require(idempotencyKey == null || '\u0000' !in idempotencyKey) { "idempotencyKey must not hold a NUL character: no store finds a run by such a key." }
        val (sql, parameters) = listRunsQuery(limit, afterRunId, status, idempotencyKey)
        return withContext(dispatcher) {
            transactions.run { connection -> connection.query(sql, *parameters.toTypedArray(), read = ::snapshotOf) }.map { it() }
        }
    }

    /** The statement of [listRuns] and its parameters. A key the index holds is asked for as [INDEXED_KEY] says; any other reads every step. */
    internal fun listRunsQuery(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): Pair<String, List<Any?>> {
        val clauses = ArrayList<String>()
        val parameters = ArrayList<Any?>()
        fun narrow(clause: String, value: Any?) {
            clauses += clause
            parameters += value
        }
        afterRunId?.let { narrow("run_id > ?", it) }
        status?.let { narrow("status = ?", runStatusColumn(it)) }
        idempotencyKey?.let { key ->
            val indexed = if (key.codePointCount(0, key.length) <= INDEXED_KEY_LENGTH) " AND $INDEXED_KEY" else ""
            narrow("run_id IN (SELECT run_id FROM $steps WHERE idempotency_key = ?$indexed)", key)
        }
        val where = if (clauses.isEmpty()) "" else clauses.joinToString(" AND ", prefix = "WHERE ", postfix = " ")
        return "SELECT run_id, version, status, payload FROM $runs ${where}ORDER BY run_id LIMIT ?" to parameters + limit
    }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be RunSnapshot.NO_VERSION (0) or a version returned by the store; got $expectedVersion."
        }
        val lease = leaseOf(this, runId)
        return withContext(dispatcher) {
            val payload = content.encode(encodeRunPayload(state), runPlace(runId, "payload"))
            transactions.run(contended = { contention(runId, expectedVersion, it) }, failed = changeFailed(runId, "it was saved")) { connection ->
                saveOn(connection, runId, status, state, payload, expectedVersion, lease)
            }
        }
    }

    /** [saveRun] on [connection], in a transaction the caller ends; [payload] is [state] as its column holds it. */
    private fun saveOn(
        connection: Connection,
        runId: String,
        status: RunStatus,
        state: JsonElement,
        payload: String,
        expectedVersion: Long,
        lease: RunLeaseElement?,
    ): Long {
        val next = expectedVersion + 1
        if (expectedVersion == RunSnapshot.NO_VERSION) connection.update(insertLegacyModeSql, runId)
        val row = guard(connection, runId, lease)
        val leasedEpoch = if (row != null && row.leased) checkNotNull(lease).grant.epoch else null
        val written = if (expectedVersion == RunSnapshot.NO_VERSION) {
            if (row != null && row.leased && row.created && readRun(connection, runId) == null) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound, expectedVersion, RunSnapshot.NO_VERSION)
            }
            connection.update(insertRunSql, runId, next, runStatusColumn(status), payload).also { inserted ->
                if (inserted == 1 && row != null && row.leased) connection.update(markCreatedSql, runId)
                if (inserted == 1) {
                    records.open(connection, runId, saveFact(null, status, next, epoch = leasedEpoch), eventTime(connection))
                }
            }
        } else {
            val previous = connection.query(selectStatusSql, runId) { runStatusOf(runs, runId, it.getString(1)) to it.getLong(2) }
                .singleOrNull()?.takeIf { it.second == expectedVersion }?.first
            connection.update(updateRunSql, next, runStatusColumn(status), payload, runId, expectedVersion).also { updated ->
                if (updated == 1) {
                    markStopSeen(connection, runId, status, state)
                    val finishes = status == RunStatus.Finished
                    val open = if (finishes) connection.query(countStartedStepsSql, runId) { it.getLong(1) }.single() else null
                    val fact = saveFact(previous ?: status, status, next, state = state, openSteps = open)
                    val whenFull = if (finishes) WhenFull.Record else WhenFull.Refuse
                    records.record(connection, runId, listOf(fact), eventTime(connection), whenFull)
                }
            }
        }
        if (written != 1) throw runConflict(connection, runId, expectedVersion)
        recheck(connection, runId, row)
        return next
    }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Start, KeptEnd(intent, null), expectedVersion)

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Complete, keptEnd(result), expectedVersion)

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        changeStep(runId, step, StepChange.Fail, keptEnd(error), expectedVersion)

    override suspend fun stepOutput(runId: String, step: StepKey): String? = withContext(dispatcher) {
        val (output, record) = transactions.run(consistentRead = true, failed = readFailed(runId)) { connection ->
            val output = connection.query(selectOutputSql, runId, step.id, step.version) { it.getString(1) }.singleOrNull()
            output to if (output != null) null else connection.query(selectStepSql, runId, step.id, step.version) { stepOf(runId, it) }.singleOrNull()
        }
        output?.let { content.decode(it, stepPlace(runId, step, "output")) } ?: record?.let { textInEnd(it()) }
    }

    override suspend fun limitTotal(key: String): LimitTotal = withContext(dispatcher) {
        transactions.run(consistentRead = true) { connection -> total(connection, key) }
    }

    override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal {
        requireCountable(key, amount)
        if (amount == 0L) return limitTotal(key)
        return withContext(dispatcher) {
            transactions.run(waitsForWriters = true) { connection ->
                connection.update(insertTotalSql, key)
                connection.update(addTotalSql, LARGEST_TOTAL - amount, amount, key)
                total(connection, key)
            }
        }
    }

    private fun total(connection: Connection, key: String): LimitTotal =
        connection.query(selectTotalSql, key) { LimitTotal(used = it.getLong(1), held = it.getLong(2)) }.singleOrNull() ?: LimitTotal(0, 0)

    /** Holds each of [holds] while its total stays within its limit; throws, so that the transaction rolls back, when one does not. */
    private fun hold(connection: Connection, runId: String, step: StepKey, holds: List<LimitHold>) {
        for (hold in holds) {
            do {
                connection.update(insertTotalSql, hold.key)
                val held = connection.update(holdTotalSql, hold.amount, hold.key, hold.amount, hold.max ?: LARGEST_TOTAL) == 1
                // A total that is gone was deleted by the application between the two statements, and is not over its limit.
                if (!held && connection.query(selectTotalSql, hold.key) { it.getLong(1) }.isNotEmpty()) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.LimitReached, step = step)
                }
            } while (!held)
        }
    }

    /** Ends each of [holds], moved to used or dropped; a total the application deleted meanwhile is made again for what was used. */
    private fun settle(connection: Connection, holds: List<LimitHold>, used: Boolean) {
        for (hold in holds) {
            do {
                if (used) connection.update(insertTotalSql, hold.key)
                val settled = connection.update(settleTotalSql, if (used) hold.amount else 0L, hold.amount, hold.amount, hold.key) == 1
            } while (used && !settled)
        }
    }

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
        val next = expectedVersion + 1
        val lease = leaseOf(this, runId)
        return withContext(dispatcher) {
            val payload = content.encode(encodeApprovalPayload(binding, expiresAt), approvalPlace(runId, approvalId, "payload"))
            transactions.run(
                contended = { contention(runId, expectedVersion, it) },
                failed = changeFailed(runId, "approval '$approvalId' was requested"),
            ) { connection ->
                val row = guard(connection, runId, lease)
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
                records.record(connection, runId, listOf(approvalFact("approval.requested", binding.step, approvalId, next)), eventTime(connection))
                recheck(connection, runId, row)
                next
            }
        }
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        decide(runId, approvalId, approved, decidedBy, null, null)

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject?,
    ): ApprovalRecord? {
        requireNote(note)
        require(approved || arguments == null) { "Only an approval takes changed arguments; decide without them." }
        return decide(runId, approvalId, approved, decidedBy, arguments, note)
    }

    override suspend fun approveWithArguments(
        runId: String,
        approvalId: String,
        arguments: JsonObject,
        decidedBy: String,
    ): ApprovalRecord? = decide(runId, approvalId, approved = true, decidedBy, arguments, null)

    private suspend fun decide(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        edited: JsonObject?,
        note: String?,
    ): ApprovalRecord? {
        require(decidedBy.isNotBlank()) { "decidedBy must name who decided, such as the approver's principal id." }
        val state = approvalStateColumn(if (approved) ApprovalState.Approved else ApprovalState.Denied)
        val decision = withContext(dispatcher) {
            val editedColumn = edited?.let { content.encode(encodeEditedArguments(it), approvalPlace(runId, approvalId, "edited_arguments")) }
            val noteColumn = note?.let { content.encode(it, approvalPlace(runId, approvalId, "note")) }
            transactions.run(
                contended = { contention(runId, null, it) },
                failed = changeFailed(runId, "approval '$approvalId' was decided"),
            ) { connection ->
                val now = timeOn(connection)
                val decided = connection.update(decideApprovalSql, state, decidedBy, now.toString(), editedColumn, noteColumn, runId, approvalId) == 1
                val row = connection.query(selectApprovalSql, runId, approvalId) { approvalOf(runId, it) }.singleOrNull()?.invoke()
                    ?: return@run null
                var runVersion: Long? = null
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
                    runVersion = run?.second
                }
                fun recordDecision(kind: String) = runVersion?.let { version ->
                    records.record(connection, runId, listOf(approvalFact(kind, row.payload.binding.step, approvalId, version)), now.toEpochMilli())
                }
                when {
                    !decided && row.state == ApprovalState.Expired ->
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
                    !decided ->
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalDecided, approvalId = approvalId)
                    !now.isBefore(row.payload.expiresAt) -> {
                        connection.update(expireApprovalSql, runId, approvalId)
                        recordDecision("approval.expired")
                        Decision.Expired
                    }
                    else -> {
                        recordDecision(if (approved) "approval.approved" else "approval.denied")
                        // The row has what this call wrote, so there is nothing to decode.
                        Decision.Decided(row.toRecord(now, edited, note))
                    }
                }
            }
        }
        return when (decision) {
            null -> null
            is Decision.Decided -> decision.record
            Decision.Expired -> throw ExecutionConflictException(runId, ExecutionConflictReason.ApprovalExpired, approvalId = approvalId)
        }
    }

    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest {
        val asked = StopRequest(UUID.randomUUID().toString(), by, reason, resumable, Instant.EPOCH, seen = false)
        return withContext(dispatcher) {
            transactions.run(contended = { contention(runId, null, it) }, failed = changeFailed(runId, "it was asked to stop")) { connection ->
                // Locks the run's row on both databases before it is read, so that no start and no save comes between.
                if (connection.update(lockRunSql, runId) != 1) throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
                val (current, status, version) = connection.query(selectStopSql, runId) { row ->
                    Triple(stopOf(runId, row), runStatusOf(runs, runId, row.getString(3)), row.getLong(4))
                }.single()
                if (current != null && (status == RunStatus.Finished || !current.givesWayTo(resumable))) return@run current
                if (status == RunStatus.Finished) {
                    throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = version)
                }
                val at = eventTime(connection)
                val stored = asked.withRequestedAt(Instant.ofEpochMilli(at)).withSeen(resumable && status == RunStatus.Waiting)
                val column = content.encode(encodeStopRequest(stored), runPlace(runId, "stop_request"))
                connection.update(requestStopSql, column, stored.id.takeIf { stored.seen }, runId)
                // A full record must not keep a run from being stopped.
                records.record(connection, runId, listOf(stored.fact()), at, WhenFull.Skip)
                stored
            }
        }
    }

    override suspend fun stopRequest(runId: String): StopRequest? = withContext(dispatcher) {
        transactions.run(failed = readFailed(runId)) { connection -> storedStop(connection, runId) }
    }

    private fun storedStop(connection: Connection, runId: String): StopRequest? =
        connection.query(selectStopSql, runId) { stopOf(runId, it) }.singleOrNull()

    private fun stopOf(runId: String, row: ResultSet): StopRequest? =
        row.getString(1)?.let { decodeStopRequest(runs, runId, content.decode(it, runPlace(runId, "stop_request")), row.getString(2)) }

    /** Marks the request to stop [runId] as seen when the save of [status] with [state] came to it; the run's row is locked. */
    private fun markStopSeen(connection: Connection, runId: String, status: RunStatus, state: JsonElement) {
        if (status != RunStatus.Waiting && stopIdIn(state) == null) return
        val stop = storedStop(connection, runId) ?: return
        if (!stop.seen && stop.seenBy(status, state)) connection.update(seenStopSql, stop.id, runId)
    }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? {
        return withContext(dispatcher) {
            val (now, row) = transactions.run(failed = readFailed(runId)) { connection ->
                timeOn(connection) to connection.query(selectApprovalSql, runId, approvalId) { approvalOf(runId, it) }.singleOrNull()
            }
            row?.invoke()?.toRecord(now)
        }
    }

    override suspend fun approvalReference(runId: String, approvalId: String): String? {
        return withContext(dispatcher) {
            transactions.run(failed = readFailed(runId)) { connection ->
                connection.query(selectReferenceSql, runId, approvalId) { it.getString(1) }.singleOrNull()
            }
        }
    }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? {
        if (reference.isEmpty()) return null
        return withContext(dispatcher) {
            val (now, row) = transactions.run { connection ->
                timeOn(connection) to connection.query(selectApprovalByReferenceSql, reference) { row -> approvalOf(row.getString(8), row) }.singleOrNull()
            }
            row?.invoke()?.toRecord(now)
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
        val sql = "SELECT a.approval_id, a.state, a.payload, a.decided_by, a.decided_at, a.edited_arguments, a.note, a.run_id " +
            "FROM $approvals a JOIN $runs r ON r.run_id = a.run_id WHERE $where " +
            "ORDER BY a.expires_at, a.run_id, a.approval_id LIMIT ?"
        return withContext(dispatcher) {
            val (now, rows) = transactions.run(consistentRead = true) { connection ->
                timeOn(connection) to connection.query(sql, *parameters.toTypedArray()) { row -> approvalOf(row.getString(8), row) }
            }
            rows.map { it().toRecord(now) }
        }
    }

    /**
     * Deletes the runs that are `Finished` and last changed before [before], the oldest change first and at most
     * [limit] of them, each with its steps, approvals, lease row and run record, in one transaction. Returns how many
     * runs went: call it again while that is [limit]. A run that is not `Finished` is never touched, whatever its age;
     * finish an abandoned one first, with `finishRun` or `finishExpiredTurns` of kait-core.
     *
     * A run that was finished over a started step, as `finishRun` does only when told to, goes like any other, and with
     * it the only record here that the outcome of that step is unknown.
     *
     * The age is read from the time the database wrote with the last change, not from the `clock` this store was given;
     * on SQLite that time is in whole seconds and a run changed in the second of [before] stays. Two kinds of finished
     * runs stay for now: one whose run lease is still held, and the run of a child agent while the run above it is not
     * finished, because that run still reads its answer.
     *
     * What such a step held of a tool's limit ([limitTotal]) goes to `used` with it, since the call may have run, and every
     * total stays.
     *
     * Deleting removes what keeps work from running twice: a deleted run id is a new run to the next `start` or
     * `runScope`, numbered from version 1 again. Choose [before] further back than the last retry or resume of a run
     * can come. A database failure throws the driver's [SQLException], and then nothing was deleted; so does KAIT-E259 for
     * a started step or a child agent's run that this store's `codec` cannot read, since it cannot tell what they hold. The files a
     * [JdbcFileStore] keeps for a deleted run under this prefix in this database go with it, in the same transaction.
     */
    public suspend fun deleteFinishedRuns(before: Instant, limit: Int): Int {
        require(limit > 0) { "limit must be positive; got $limit." }
        val cutoff = changedBefore(before)
        return withContext(dispatcher) {
            transactions.run(waitsForWriters = true) { connection ->
                // On SQLite a write comes first, so the transaction never upgrades a read lock.
                if (dialect == JdbcDialect.Sqlite) connection.update(lockLeaseSql, "")
                deleteOldest(connection, cutoff, limit, withFiles = fileTables.exist(connection))
            }
        }
    }

    /** Deletes up to [limit] finished runs changed before [cutoff], reading on past the ones that have to stay. */
    private fun deleteOldest(connection: Connection, cutoff: Any, limit: Int, withFiles: Boolean): Int {
        var deleted = 0
        val open = mutableListOf<LimitHold>()
        var page = connection.query(finishedFirstSql, cutoff, limit, read = ::finishedOf)
        while (true) {
            for (run in page) {
                if (deleted < limit && deleteFinished(connection, run, cutoff, withFiles, open)) deleted++
            }
            if (deleted == limit || page.size < limit) break
            val last = page.last()
            page = connection.query(finishedAfterSql, cutoff, last.changedAt, last.runId, limit, read = ::finishedOf)
        }
        // After every run, in the order of the keys, so that a start that holds several totals never waits for one of these in turn.
        settle(connection, open.sortedBy { it.key }, used = true)
        return deleted
    }

    /**
     * Deletes every row of [run], locked in the order a change locks them, and adds what its steps without an end hold to
     * [open]; false when the run has to stay.
     */
    private fun deleteFinished(connection: Connection, run: FinishedRow, cutoff: Any, withFiles: Boolean, open: MutableList<LimitHold>): Boolean {
        val lease = readLease(connection, run.runId)
        if (lease?.nonce != null && maxOf(lease.lastMs, leaseTime(connection)) < lease.untilMs) return false
        if (awaitedByParent(connection, run)) return false
        if (connection.update(deleteFinishedSql, run.runId, cutoff) != 1) return false
        connection.query(selectStartedPayloadsSql, run.runId) { it.getString(1) to StepKey(it.getString(2), it.getInt(3)) }
            .forEach { (payload, step) -> open += heldBy(startedIntent(content.decode(payload, stepPlace(run.runId, step, "payload")))) }
        connection.update(deleteStepsSql, run.runId)
        connection.update(deleteApprovalsSql, run.runId)
        records.drop(connection, run.runId)
        connection.update(deleteLeaseSql, run.runId)
        if (withFiles) fileTables.deleteRun(connection, run.runId)
        return true
    }

    /** Whether [run] is a child agent's run whose parent is stored and not finished: a resume still reads it. */
    private fun awaitedByParent(connection: Connection, run: FinishedRow): Boolean {
        if (run.childPayload == null) return false
        val state = readRunPayload(run.runId, run.childPayload) as? JsonObject
        val child = state?.get("child") as? JsonObject
        val parentId = (child?.get("parentId") as? JsonPrimitive)?.content ?: return false
        val parent = connection.query(selectStatusSql, parentId) { it.getString(1) }.singleOrNull()
        return parent != null && parent != RUN_FINISHED
    }

    private fun finishedOf(row: ResultSet): FinishedRow = FinishedRow(
        runId = row.getString(1),
        changedAt = when (dialect) {
            JdbcDialect.Sqlite -> row.getString(2)
            JdbcDialect.PostgreSql -> row.getObject(2, OffsetDateTime::class.java)
        },
        childPayload = row.getString(3),
    )

    /** [before] as `updated_at` holds it, within the years both databases can compare. */
    private fun changedBefore(before: Instant): Any {
        val at = before.coerceIn(earliestChange, latestChange)
        return when (dialect) {
            JdbcDialect.Sqlite -> sqliteSecond.format(at)
            JdbcDialect.PostgreSql -> at.atOffset(ZoneOffset.UTC)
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
        end: KeptEnd,
        expectedVersion: Long,
    ): Long {
        requireRecordedVersion(expectedVersion)
        val payload = end.payload
        val lease = leaseOf(this, runId)
        val failed = if (change == StepChange.Start) {
            changeFailed(runId, "step '${step.id}' version ${step.version} was started")
        } else {
            recordFailed(runId, step)
        }
        return withContext(dispatcher) {
            // The end of a step is stored with its start, so only a start and the text kept apart are encoded before the run is locked.
            val started = if (change == StepChange.Start) startedRow(runId, step, payload, expectedVersion + 1) else null
            val output = end.output?.let { content.encode(it, stepPlace(runId, step, "output")) }
            transactions.run(
                waitsForWriters = true,
                contended = { contention(runId, expectedVersion, it) },
                failed = failed,
            ) { connection ->
                val before = changeOn(connection, runId, step, change, payload, started, output, expectedVersion, lease)
                if (before != null) connection.rollback()
                before?.runVersion ?: (expectedVersion + 1)
            }
        }
    }

    /**
     * [changeStep] on [connection], in a transaction the caller ends. Returns the record of a step that already ended with
     * [payload]: the caller then rolls back what this wrote. [started] is the step's row for a start, [output] the text kept apart.
     */
    private fun changeOn(
        connection: Connection,
        runId: String,
        step: StepKey,
        change: StepChange,
        payload: JsonElement,
        started: String?,
        output: String?,
        expectedVersion: Long,
        lease: RunLeaseElement?,
    ): StepRecord? {
        val next = expectedVersion + 1
        val holds = if (change == StepChange.Start) limitHolds(payload) else emptyList()
        val guarded = guard(connection, runId, lease)
        val moved = connection.update(bumpRunSql, next, runId, expectedVersion) == 1
        // Another worker can create the run between the two statements, under a lease that only a second look finds.
        val row = if (guarded == null && moved) guard(connection, runId, lease) else guarded
        val found = connection.query(selectStepSql, runId, step.id, step.version) { stepOf(runId, it) to it.getObject(7)?.let { _ -> it.getLong(7) } }
            .singleOrNull()?.let { (record, epoch) -> record() to epoch }
        val existing = found?.first
        if (existing != null && repeats(existing, change, payload)) return existing
        if (!moved) throw runConflict(connection, runId, expectedVersion)
        when (existing) {
            null -> Unit
            is StepRecord.Started -> if (change == StepChange.Start) {
                throw ExecutionConflictException(runId, ExecutionConflictReason.StepOutcomeUnknown, step = step)
            } else if (change == StepChange.Fail && row != null && row.leased && found.second != lease?.grant?.epoch &&
                writeLeaseLive(existing, leaseTime(connection))
            ) {
                // Only a failure can turn out wrong: what the starting worker sent may still land until this lease ends.
                val until = writeLeaseEnd(existing)
                throw ExecutionConflictException(runId, ExecutionConflictReason.StepRunning, null, null, step, null, false, until)
            }
            is StepRecord.Completed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepCompleted, step = step)
            is StepRecord.Failed -> throw ExecutionConflictException(runId, ExecutionConflictReason.StepFailed, step = step)
        }
        if (change == StepChange.Start && storedStop(connection, runId)?.open == true) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.StopRequested, step = step)
        }
        val record = when (change) {
            StepChange.Start -> StepRecord.Started(step, payload, next)
            StepChange.Complete -> StepRecord.Completed(step, existing?.intent, payload, next)
            StepChange.Fail -> StepRecord.Failed(step, existing?.intent, payload, next)
        }
        val stored = started ?: content.encode(encodeStepPayload(record), stepPlace(runId, step, "payload"))
        val kept = stepColumns(record)
        if (existing == null) {
            val startEpoch: Any = if (row != null && row.leased) checkNotNull(lease).grant.epoch else NullInteger
            connection.update(
                insertStepSql, runId, step.id, step.version, stepStateColumn(record), next, stored, kept.tool,
                kept.idempotencyKey, kept.outcome, output, timestampParameter(timeOn(connection)), startEpoch,
            )
        } else {
            connection.update(
                updateStepSql, stepStateColumn(record), next, stored, kept.tool, kept.idempotencyKey, kept.outcome, output, runId,
                step.id, step.version,
            )
        }
        val kind = when (change) {
            StepChange.Start -> "step.started"
            StepChange.Complete -> "step.completed"
            StepChange.Fail -> "step.failed"
        }
        val ownerEnds = found?.second?.takeIf { row != null && row.leased }?.let { it == checkNotNull(lease).grant.epoch }
        val used = if (change == StepChange.Start) usedApproval(connection, runId, payload) else null
        val unused = if (change == StepChange.Fail && existing == null) expiredUnused(connection, runId, step) else null
        val facts = listOfNotNull(
            stepFact(kind, step, payload, next, ownerEnds),
            used?.let { approvalFact("approval.used", step, it, next) },
            unused?.let { approvalFact("approval.expired", step, it, next) },
        )
        hold(connection, runId, step, holds)
        // A step on record is a started one here, so this change ends it.
        if (existing != null) settle(connection, heldBy(existing.intent), used = change == StepChange.Complete)
        records.record(connection, runId, facts, eventTime(connection), if (existing == null) WhenFull.Refuse else WhenFull.Record)
        recheck(connection, runId, row)
        return null
    }

    /** A started step as its row holds it, for the change that makes [version] of the run. */
    private fun startedRow(runId: String, step: StepKey, intent: JsonElement, version: Long): String =
        content.encode(encodeStepPayload(StepRecord.Started(step, intent, version)), stepPlace(runId, step, "payload"))

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T =
        runUnderLease(this, runId, leaseTiming, ::acquire, { renew(it) }, { release(it) }, block)

    override suspend fun checkRunLease(runId: String) {
        currentCoroutineContext().ensureActive()
        val lease = leaseOf(this, runId)
        if (lease != null) {
            if (!lease.live) throw noLiveLease(runId)
            withContext(dispatcher) { transactions.run(failed = readFailed(runId)) { connection -> guard(connection, runId, lease) } }
            return
        }
        val leased = withContext(dispatcher) {
            transactions.run(failed = readFailed(runId)) { connection ->
                connection.query("SELECT mode FROM $leases WHERE run_id = ?", runId) { it.getString(1) }.singleOrNull()
            }
        }
        if (leased != null && leased != MODE_LEGACY) throw noLiveLease(runId)
    }

    private suspend fun acquire(runId: String, nonce: String): LeaseGrant {
        // withContext drops its result when the caller was cancelled meanwhile, and nobody else would give the lease back.
        var granted: LeaseGrant? = null
        try {
            return withContext(dispatcher) { grant(runId, nonce).also { granted = it } }
        } catch (e: CancellationException) {
            granted?.let { giveBack(it, leaseTiming, ::release) }?.let(e::addSuppressed)
            throw e
        }
    }

    private suspend fun grant(runId: String, nonce: String): LeaseGrant =
        transactions.run(contended = { throw leaseHeld(runId).apply { addSuppressed(it) } }) { connection ->
            boundRenewal(connection)
            val reserved = connection.update(reserveLeaseSql, runId) == 1
            val row = readLease(connection, runId) ?: throw SQLException("Table $leases lost the row of run '$runId' while it was locked.")
            val run = readRun(connection, runId)
            if (reserved && run != null) throw noLiveLease(runId)
            if (!row.leased) throw noLiveLease(runId)
            if (row.created && run == null) throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            if (run?.status == RunStatus.Finished) throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished)
            val now = observe(connection, runId, row)
            if (row.nonce != null && now < row.untilMs) {
                val until = Instant.ofEpochMilli(row.untilMs)
                throw ExecutionConflictException(runId, ExecutionConflictReason.StepRunning, null, null, null, null, false, until)
            }
            grantOn(connection, runId, row, nonce, now, recorded = run != null)
        }

    /** Gives the lease of [runId], whose locked [row] is not live at [now], to [nonce]; [recorded] when the run is there. */
    private fun grantOn(connection: Connection, runId: String, row: LeaseRow, nonce: String, now: Long, recorded: Boolean): LeaseGrant {
        val epoch = checked(runId) { Math.addExact(row.epoch, 1L) }
        connection.update(grantLeaseSql, epoch, nonce, checked(runId) { Math.addExact(now, leaseTiming.ttlMillis) }, now, runId)
        if (recorded) {
            val lost = if (row.nonce != null) listOf(storeFact("lease.lost", "epoch" to row.epoch)) else emptyList()
            records.record(connection, runId, lost + storeFact("lease.acquired", "epoch" to epoch), now, WhenFull.Skip)
        }
        return LeaseGrant(runId, epoch, nonce)
    }

    /** Not on [dispatcher], whose threads the work under the lease may hold: runUnderLease calls it on threads for renewals. */
    private suspend fun renew(grant: LeaseGrant) {
        transactions.run { connection ->
            boundRenewal(connection)
            val row = readLease(connection, grant.runId)
            if (row == null || row.nonce != grant.nonce || row.epoch != grant.epoch) throw noLiveLease(grant.runId)
            val now = observe(connection, grant.runId, row)
            if (now >= row.untilMs) throw noLiveLease(grant.runId)
            renewOn(connection, grant, now)
        }
    }

    private fun renewOn(connection: Connection, grant: LeaseGrant, now: Long) {
        val until = checked(grant.runId) { Math.addExact(now, leaseTiming.ttlMillis) }
        if (connection.update(renewLeaseSql, until, now, grant.runId, grant.nonce, grant.epoch) != 1) throw noLiveLease(grant.runId)
    }

    private suspend fun release(grant: LeaseGrant): Unit = withContext(dispatcher) {
        transactions.run { connection ->
            if (connection.update(releaseLeaseSql, grant.runId, grant.nonce, grant.epoch) == 1) {
                val status = connection.query(selectStatusSql, grant.runId) { it.getString(1) }.singleOrNull()
                if (status != null && status != RUN_FINISHED) {
                    records.record(
                        connection, grant.runId, listOf(storeFact("lease.released", "epoch" to grant.epoch)), leaseTime(connection),
                        WhenFull.Skip,
                    )
                }
            }
        }
    }

    override suspend fun runRecord(runId: String): JsonObject {
        val (read, live) = withContext(dispatcher) {
            val stored = transactions.run(consistentRead = true, failed = readFailed(runId)) { connection ->
                val status = connection.query(selectStatusSql, runId) { it.getString(1) }.singleOrNull() ?: throw runNotFound(runId)
                val read = records.read(connection, runId) ?: throw recordUnreadable(runId, "the run has no row in ${records.heads}")
                val leaseNow = leaseTime(connection)
                val lease = connection.query(selectLeaseStateSql, runId) { Triple(it.getString(1), it.getLong(2), it.getLong(3)) }.singleOrNull()
                val approvalNow = timeOn(connection)
                val stepRows = connection.query(selectStepsSql, runId) { row -> stepOf(runId, row) }
                val approvalRows = connection.query(selectApprovalsSql, runId) { row -> approvalOf(runId, row) }
                val decoded = {
                    val stepRecords = stepRows.map { it() }
                    val asked = approvalRows.map { it().toRecord(approvalNow) }
                    read to RecordLiveness(
                        leaseLive = lease != null && lease.first != null && maxOf(lease.third, leaseNow) < lease.second,
                        stepLeaseLive = stepRecords.any { it is StepRecord.Started && writeLeaseLive(it, leaseNow) },
                        awaitingDecision = asked.any { it.state == ApprovalState.Pending },
                        runFinished = status == RUN_FINISHED,
                        approvalExpired = expiredUndecided(asked, stepRecords),
                        atMs = approvalNow.toEpochMilli(),
                    )
                }
                decoded
            }
            stored()
        }
        val (head, events) = read
        return runRecordJson(runId, head.recordId, head.coverage, events, live, head.format, head.table)
    }

    override suspend fun runConfigurations(runId: String): List<JsonObject?> {
        val (head, events, documents) = withContext(dispatcher) {
            transactions.run(consistentRead = true, failed = readFailed(runId)) { connection ->
                connection.query(selectStatusSql, runId) { it.getString(1) }.singleOrNull() ?: throw runNotFound(runId)
                val (head, events) = records.read(connection, runId) ?: throw recordUnreadable(runId, "the run has no row in ${records.heads}")
                val documents = configurationsUsed(head.coverage, events).filterNotNull().distinct().associateWith { config ->
                    connection.query(selectConfigSql, config) { it.getString(1) }.singleOrNull()
                        ?.let { payload -> runCatching { Json.parseToJsonElement(payload) as JsonObject }.getOrNull() }
                }
                Triple(head, events, documents)
            }
        }
        // Checks the record as runRecord does, so that a list is never read from one that is refused.
        runRecordJson(runId, head.recordId, head.coverage, events, RecordLiveness(false, false, false), head.format, head.table)
        return configurationDocuments(runId, configurationsUsed(head.coverage, events), documents)
    }

    override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
        val input = runEventInput(runId, eventId, event)
        val lease = leaseOf(this, runId)
        withContext(dispatcher) {
            transactions.run(
                contended = { contention(runId, null, it) },
                failed = recordFailed(runId, null),
            ) { connection ->
                val row = guard(connection, runId, lease)
                val version = connection.query(selectStatusSql, runId) { it.getLong(2) }.singleOrNull() ?: throw runNotFound(runId)
                input.document?.let { connection.update(insertConfigSql, configOf(it), it.toString(), eventTime(connection)) }
                val head = records.lock(connection, runId) ?: throw recordUnreadable(runId, "the run has no row in ${records.heads}")
                when (records.repeats(connection, runId, eventId, input)) {
                    true -> return@run
                    false -> throw recordConflict(runId)
                    null -> Unit
                }
                if (head.sealed) throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, version, version)
                records.append(connection, runId, head, input, eventId, eventTime(connection))
                recheck(connection, runId, row)
            }
        }
    }

    /** The store's time for an event, in epoch milliseconds: [clock]'s, or the database's. */
    private fun eventTime(connection: Connection): Long = timeOn(connection).toEpochMilli()

    /** The approval a step's [intent] names, when it is an approved approval of [runId]: starting the step uses it. */
    private fun usedApproval(connection: Connection, runId: String, intent: JsonElement): String? {
        val id = ((intent as? JsonObject)?.get("approvalId") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val state = connection.query(selectApprovalStateSql, runId, id) { it.getString(1) }.singleOrNull() ?: return null
        return id.takeIf { approvalStateOf(approvals, runId, id, state) == ApprovalState.Approved }
    }

    /**
     * The last approval asked for [step], which ends without a start, when nobody decided it in time, which it stores, or
     * nothing used it in time.
     */
    private fun expiredUnused(connection: Connection, runId: String, step: StepKey): String? {
        fun asked() = connection.query(selectApprovalsSql, runId) { approvalOf(runId, it) }.map { it() }.lastOrNull { it.payload.binding.step == step }
        val approval = asked()?.takeIf { !timeOn(connection).isBefore(it.payload.expiresAt) } ?: return null
        val pending = approval.state == ApprovalState.Pending
        if (pending && connection.update(expirePendingSql, runId, approval.approvalId) == 1) return approval.approvalId
        // Someone decided it since it was read.
        val decided = if (pending) asked() else approval
        return decided?.takeIf { it.state == ApprovalState.Approved }?.approvalId
    }

    /**
     * Locks [runId]'s lease row, first in every change, and checks that a coroutine holding [lease] may change the
     * run: returns the row, or null for an id without one, which no lease ever reserved.
     */
    private fun guard(connection: Connection, runId: String, lease: RunLeaseElement?): LeaseRow? {
        val row = readLease(connection, runId) ?: return null
        if (!row.leased) return row
        if (lease == null || !lease.active || row.nonce != lease.grant.nonce || row.epoch != lease.grant.epoch) {
            throw noLiveLease(runId)
        }
        if (observe(connection, runId, row) >= row.untilMs) throw noLiveLease(runId)
        return row
    }

    /** Checks a leased run's lease again on the database's time just before the change commits; the change rolls back if it ended. */
    private fun recheck(connection: Connection, runId: String, row: LeaseRow?) {
        if (row == null || !row.leased) return
        if (observe(connection, runId, row) >= row.untilMs) throw noLiveLease(runId)
    }

    /** [readLease], which makes the row of a run that is not there yet, in the mode of one created outside any lease. */
    private fun lockedLease(connection: Connection, runId: String): LeaseRow {
        while (true) {
            connection.update(insertLegacyModeSql, runId)
            // Null when the row that was there was deleted before this locked it.
            readLease(connection, runId)?.let { return it }
        }
    }

    /** Locks and reads [runId]'s lease row; on SQLite a write comes first, so the transaction never upgrades a read lock. */
    private fun readLease(connection: Connection, runId: String): LeaseRow? {
        if (dialect == JdbcDialect.Sqlite) connection.update(lockLeaseSql, runId)
        return connection.query(selectLeaseSql, runId) { r ->
            LeaseRow(
                leased = when (val mode = r.getString(1)) {
                    MODE_LEASED -> true
                    MODE_LEGACY -> false
                    else -> throw KaitConfigurationException(
                        "KAIT-E217",
                        "Table $leases holds mode '$mode' for run '$runId', which no store wrote; nothing was changed. " +
                            "Set it to '$MODE_LEGACY' or '$MODE_LEASED'.",
                    )
                },
                created = r.getInt(2) != 0,
                epoch = r.getLong(3),
                nonce = r.getString(4),
                untilMs = r.getLong(5),
                lastMs = r.getLong(6),
            )
        }.singleOrNull()
    }

    /** The database's time in milliseconds, never earlier than the row's last observed time, which it moves up. */
    private fun observe(connection: Connection, runId: String, row: LeaseRow): Long {
        val now = maxOf(row.lastMs, leaseTime(connection))
        connection.update(observeLeaseSql, now, runId, now)
        return now
    }

    /** The database's own time, read after the locks taken so far, floored to the millisecond; [clock] is not used. */
    private fun leaseTime(connection: Connection): Long =
        (connection.query(leaseTimeSql) { timestampOf(it, 1) }.singleOrNull()
            ?: throw SQLException("The database returned no readable time for: $leaseTimeSql")).toEpochMilli()

    /**
     * Run [runId] on the [connection] of a transaction this store does not end, for [transactionStep]. It is locked for the rest
     * of that transaction by the row every change of a run locks first, and read after that: a call that comes while another one
     * makes, changes or deletes the run waits for it and then sees all of what it did. No row that other runs share is locked.
     */
    internal inner class LockedRun(private val connection: Connection, private val runId: String) {
        private val row: LeaseRow = lockedLease(connection, runId)

        val stored: StoredRun? = storedOn(connection, runId)?.invoke()

        /** Until when another worker holds the lease of the run; null when none does. */
        val heldUntil: Instant? =
            if (row.nonce != null && observe(connection, runId, row) < row.untilMs) Instant.ofEpochMilli(row.untilMs) else null

        /** The lease this transaction took, which nobody else ever sees; null for a run that has none. */
        private var lease: RunLeaseElement? = null

        private var version: Long = stored?.run?.version ?: RunSnapshot.NO_VERSION

        /** Makes the run when there is none, and starts [step] with [intent]. */
        fun start(step: StepKey, intent: JsonElement) {
            if (row.leased) {
                val grant = grantOn(connection, runId, row, leaseTiming.newNonce(), observe(connection, runId, row), recorded = stored != null)
                lease = RunLeaseElement(this@JdbcExecutionStore, runId, grant, null, leaseTiming, leaseTiming.timeSource.markNow())
            }
            if (stored == null) save(RunStatus.Running)
            changeOn(connection, runId, step, StepChange.Start, intent, startedRow(runId, step, intent, version + 1), null, version, lease)
            version++
        }

        /** Completes [step] with [result], finishes the run and gives up the lease. */
        fun complete(step: StepKey, result: JsonElement) {
            // The row is locked since the lease was taken, so nobody took it however long that is ago.
            lease?.grant?.let { renewOn(connection, it, observe(connection, runId, row)) }
            changeOn(connection, runId, step, StepChange.Complete, result, null, null, version, lease)
            version++
            save(RunStatus.Finished)
            lease?.grant?.let { connection.update(releaseLeaseSql, runId, it.nonce, it.epoch) }
        }

        private fun save(status: RunStatus) {
            val state = JsonObject(emptyMap())
            version = saveOn(connection, runId, status, state, content.encode(encodeRunPayload(state), runPlace(runId, "payload")), version, lease)
        }
    }

    /** On PostgreSQL, bounds how long a lease transaction waits for a lock or a statement. */
    private fun boundRenewal(connection: Connection) {
        if (dialect != JdbcDialect.PostgreSql) return
        val bound = leaseTiming.renewEvery.inWholeMilliseconds.coerceAtLeast(100)
        connection.createStatement().use { statement ->
            statement.execute("SET LOCAL lock_timeout = '${bound}ms'")
            statement.execute("SET LOCAL statement_timeout = '${bound}ms'")
        }
    }

    private inline fun checked(runId: String, block: () -> Long): Long = try {
        block()
    } catch (overflow: ArithmeticException) {
        throw KaitConfigurationException(
            "KAIT-E217",
            "Table $leases holds a lease number or time for run '$runId' too large to move on, which no store " +
                "wrote; nothing was changed. Correct the row by hand.",
            overflow,
        )
    }

    /** Whether the lease in a started step's intent is live at [nowMs], so its call may still run; one with no readable end is. */
    private fun writeLeaseLive(step: StepRecord, nowMs: Long): Boolean =
        writeLeaseText(step) != null && writeLeaseEnd(step)?.let { nowMs < it.toEpochMilli() } != false

    private fun writeLeaseEnd(step: StepRecord): Instant? = writeLeaseText(step)?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private fun writeLeaseText(step: StepRecord): String? =
        ((step.intent as? JsonObject)?.get("leaseUntil") as? JsonPrimitive)?.takeIf { it.isString }?.content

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
            RunRow(row.getLong(1), runStatusOf(runs, runId, row.getString(2)), row.getString(3))
        }.singleOrNull()

    /** The step of [row], read now and decoded by the call, so that a read decodes once its connection is given back. */
    private fun stepOf(runId: String, row: ResultSet): () -> StepRecord {
        val step = StepKey(row.getString(1), row.getInt(2))
        val state = row.getString(3)
        val runVersion = row.getLong(4)
        val payload = row.getString(5)
        val at = timestampOf(row, 6)
        return {
            when (val record = decodeStepRecord(steps, runId, step, state, runVersion, content.decode(payload, stepPlace(runId, step, "payload")))) {
                is StepRecord.Started -> record.withStartedAt(at)
                else -> record
            }
        }
    }

    private fun readRunPayload(runId: String, payload: String): JsonElement =
        decodeRunPayload(runs, runId, content.decode(payload, runPlace(runId, "payload")))

    private fun readApprovalPayload(runId: String, approvalId: String, payload: String): StoredApprovalPayload =
        decodeApprovalPayload(approvals, runId, approvalId, content.decode(payload, approvalPlace(runId, approvalId, "payload")))

    private fun runPlace(runId: String, column: String) = StoredPlace("runs", column, listOf(runId))

    private fun stepPlace(runId: String, step: StepKey, column: String) =
        StoredPlace("steps", column, listOf(runId, step.id, step.version.toString()))

    private fun approvalPlace(runId: String, approvalId: String, column: String) = StoredPlace("approvals", column, listOf(runId, approvalId))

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

    /** The approval of [row], read now and decoded by the call, its changed arguments and its note only in [toRecord]. */
    private fun approvalOf(runId: String, row: ResultSet): () -> ApprovalRow {
        val approvalId = row.getString(1)
        val state = row.getString(2)
        val payload = row.getString(3)
        val decidedBy = row.getString(4)
        val decidedAt = row.getString(5)
        val edited = row.getString(6)
        val note = row.getString(7)
        return {
            ApprovalRow(
                approvalId,
                approvalStateOf(approvals, runId, approvalId, state),
                readApprovalPayload(runId, approvalId, payload),
                decidedBy,
                decidedAt?.let { decodeDecidedAt(approvals, runId, approvalId, it) },
                { edited?.let { decodeEditedArguments(approvals, runId, approvalId, content.decode(it, approvalPlace(runId, approvalId, "edited_arguments"))) } },
                { note?.let { content.decode(it, approvalPlace(runId, approvalId, "note")) } },
            )
        }
    }

    private fun ApprovalRow.toRecord(
        now: Instant,
        editedArguments: JsonObject? = this.editedArguments(),
        note: String? = this.note(),
    ): ApprovalRecord = ApprovalRecord(
        approvalId,
        payload.binding,
        payload.expiresAt,
        if (state == ApprovalState.Pending && !now.isBefore(payload.expiresAt)) ApprovalState.Expired else state,
        decidedBy,
        decidedAt,
    ).withEditedArguments(editedArguments).withNote(note)

    private fun requireRecordedVersion(expectedVersion: Long) {
        require(expectedVersion > RunSnapshot.NO_VERSION) {
            "expectedVersion must be a version returned by saveRun or a later change (1 or greater); got $expectedVersion. " +
                "Save the run first."
        }
    }

    /** Names a failure of the database in a call that changes nothing when repeated, so the runtime may repeat it. */
    private fun recordFailed(runId: String, step: StepKey?): (SQLException) -> Nothing {
        val what = if (step == null) "an event" else "the outcome of step '${step.id}' version ${step.version}"
        return databaseFailed(
            runId, step,
            "while $what of run '$runId' was recorded, so it may or may not be stored. Make the same call again: what is " +
                "already stored is not changed.",
        )
    }

    /** Names a failure of the database in a call that changes run [runId], which may have been committed before it. */
    private fun changeFailed(runId: String, change: String): (SQLException) -> Nothing = databaseFailed(
        runId, null, "while run '$runId' was changed: $change, which may or may not be stored. Load the run before changing it again.",
    )

    private fun readFailed(runId: String): (SQLException) -> Nothing =
        databaseFailed(runId, null, "while run '$runId' was read. Nothing was changed.")

    internal fun databaseFailed(runId: String, step: StepKey?, during: String): (SQLException) -> Nothing = { failure ->
        val what = when {
            isConnectionLoss(failure) -> "The database connection was lost or could not be opened"
            isMissingTable(failure, dialect) ->
                "The database lacks a table of the execution store. Call createSchema() on the store at start-up, before its first " +
                    "run. The database failed"
            else -> "The database failed"
        }
        throw StoreConnectionException(runId, step, "$what $during", failure)
    }

    /**
     * Every try of a change was aborted for contention: the change was not applied, as for any stale version. The message
     * tells the two apart by the version read here, which is the expected one when only other rows were contended for.
     */
    internal fun contention(runId: String, expectedVersion: Long?, failure: SQLException): Nothing {
        val actual = transactions.readAfter(failure) { readRun(it, runId)?.version ?: RunSnapshot.NO_VERSION }
        throw ExecutionConflictException(runId, ExecutionConflictReason.StaleVersion, expectedVersion, actual)
            .apply { addSuppressed(failure) }
    }
}

/** A SQL NULL bound to an integer column, which PostgreSQL does not accept as a text NULL. */
private object NullInteger

private fun Connection.update(sql: String, vararg parameters: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.bind(parameters)
        statement.executeUpdate()
    }

/** Runs [sql] once for each of [rows] of parameters, in one batch. */
private fun Connection.updateEach(sql: String, rows: List<List<Any?>>) {
    if (rows.isEmpty()) return
    prepareStatement(sql).use { statement ->
        rows.forEach { row ->
            statement.bind(row.toTypedArray())
            statement.addBatch()
        }
        statement.executeBatch()
    }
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
            NullInteger -> setNull(index + 1, Types.BIGINT)
            else -> throw IllegalArgumentException("Unsupported SQL parameter type ${value::class}.")
        }
    }
}

private const val SCHEMA_COMPONENT = "execution"

/** The marker row that names the oldest version whose code may use the tables. */
private const val READS_COMPONENT = "execution_reads"

/** The most characters of a key in the index. Both databases count a character outside the BMP as one. */
private const val INDEXED_KEY_LENGTH = 512

/**
 * The steps in the index of idempotency keys: a key may be of any length, and an entry of a PostgreSQL index may not. A
 * query for a key uses the index when it repeats this condition.
 */
private const val INDEXED_KEY = "length(idempotency_key) <= $INDEXED_KEY_LENGTH"

private const val UNFINISHED = "status IN ('running', 'waiting')"

/** How the runtime starts the run id of a child agent's run. */
private const val CHILD_RUN_PREFIX = "kait:child:"

/** Versions [JdbcExecutionStore.migrateSchema] moves to the current one. */
private val migrations: Map<Int, String> = (3..6).associateWith { "migrateSchema()" }

/** A run created outside any lease, which keeps its behaviour and is never leased. */
private const val MODE_LEGACY = "legacy"

/** A run created under a lease, or an id a lease reserved, which only a live lease may change. */
private const val MODE_LEASED = "leased"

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

/** What SQLite's `CURRENT_TIMESTAMP` writes, in whole seconds. */
private val sqliteSecond: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

private val earliestChange: Instant = Instant.parse("0001-01-01T00:00:00Z")

private val latestChange: Instant = Instant.parse("9999-12-31T23:59:59Z")

private val sqliteTimestampReader: DateTimeFormatter = DateTimeFormatterBuilder()
    .appendPattern("yyyy-MM-dd HH:mm:ss")
    .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
    .toFormatter()

private val prefixPattern = Regex("([A-Za-z_][A-Za-z0-9_]*\\.)?[A-Za-z_][A-Za-z0-9_]*")
