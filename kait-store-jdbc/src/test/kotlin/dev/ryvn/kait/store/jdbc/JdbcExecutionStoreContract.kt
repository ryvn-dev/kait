@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.undertest.plainText
import dev.ryvn.kait.test.ExecutionStoreContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag(ALSO_WITH_CODEC)
abstract class JdbcExecutionStoreContract : ExecutionStoreContract() {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, so each store instance has its own connections. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private lateinit var jdbcStore: JdbcExecutionStore
    private lateinit var rawSource: DataSource

    override fun createStore(clock: Clock): ExecutionStore {
        prepareStorage()
        rawSource = newDataSource()
        jdbcStore = JdbcExecutionStore(rawSource, dialect, tablePrefix, clock)
        runBlocking { jdbcStore.createSchema() }
        return jdbcStore
    }

    override fun openSameStorage(clock: Clock): ExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock)

    @Test
    fun `the store takes requests to stop a run`() {
        assertIs<RunStops>(jdbcStore)
    }

    @Test
    fun `a run's state, a step and an approver's arguments come back with their numbers as written`(): Unit = runBlocking {
        val written = """{"amount":19.90,"rate":0.123456789012345678,"lines":[100.00,1e2,{"id":123456789012345678901234567890}]}"""
        val json = Json.parseToJsonElement(written).jsonObject
        val step = StepKey("pay", 1)
        val binding = ApprovalBinding("r1", step, "pay", "sha256:0", "alice", "acme", "invoice@1")
        var version = jdbcStore.saveRun("r1", RunStatus.Running, json, RunSnapshot.NO_VERSION)
        version = jdbcStore.requestApproval("r1", "a1", binding, jdbcStore.now().plusSeconds(60), version)
        jdbcStore.approveWithArguments("r1", "a1", json, "manager-bob")
        version = jdbcStore.startStep("r1", step, json, version)
        jdbcStore.completeStep("r1", step, json, version)

        val stored = JdbcExecutionStore(newDataSource(), dialect, tablePrefix).loadRun("r1")!!

        val record = assertIs<StepRecord.Completed>(stored.stepRecord(step))
        assertEquals(
            List(4) { written },
            listOf(stored.run.state, record.intent, record.result, stored.approvalRecord("a1")!!.editedArguments).map { it.toString() },
        )
    }

    @Test
    fun `current behaviour - a run deleted with SQL and created again reuses its versions`(): Unit = runBlocking {
        val stale = jdbcStore.saveRun("r1", RunStatus.Finished, JsonPrimitive("first"), RunSnapshot.NO_VERSION)
        listOf("approvals", "steps", "runs").forEach { execute("DELETE FROM $tablePrefix$it WHERE run_id = 'r1'") }

        val recreated = jdbcStore.saveRun("r1", RunStatus.Running, JsonPrimitive("recreated"), RunSnapshot.NO_VERSION)
        val started = jdbcStore.startStep("r1", StepKey("book", 1), JsonPrimitive("stale writer"), stale)

        assertEquals(stale, recreated)
        assertIs<StepRecord.Started>(jdbcStore.loadRun("r1")!!.stepRecord(StepKey("book", 1)))
        assertEquals(started, jdbcStore.loadRun("r1")!!.run.version)
    }

    @Test
    fun `a started step records the store clock's instant to the millisecond as startedAt`(): Unit = runBlocking {
        val at = Instant.parse("2026-03-01T10:15:30.123456789Z")
        val clocked = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, Clock.fixed(at, ZoneOffset.UTC))
        var version = clocked.saveRun("r1", RunStatus.Running, buildJsonObject { put("label", "x") }, RunSnapshot.NO_VERSION)
        version = clocked.startStep("r1", StepKey("book", 1), JsonPrimitive("intent"), version)
        clocked.completeStep("r1", StepKey("quote", 1), JsonPrimitive("done"), clocked.startStep("r1", StepKey("quote", 1), JsonPrimitive("q"), version))

        val loaded = jdbcStore.loadRun("r1")!!

        assertEquals(listOf(StepKey("book", 1) to Instant.parse("2026-03-01T10:15:30.123Z")), loaded.outcomeUnknown.map { it.step to it.startedAt })
        assertIs<StepRecord.Completed>(loaded.stepRecord(StepKey("quote", 1)))
    }

    @Test
    fun `a started step stamped by the database clock reads back as startedAt`(): Unit = runBlocking {
        var version = jdbcStore.saveRun("r1", RunStatus.Running, buildJsonObject { put("label", "x") }, RunSnapshot.NO_VERSION)
        version = jdbcStore.startStep("r1", StepKey("book", 1), JsonPrimitive("intent"), version)
        execute("UPDATE ${tablePrefix}steps SET updated_at = CURRENT_TIMESTAMP WHERE run_id = 'r1'")

        val startedAt = jdbcStore.loadRun("r1")!!.outcomeUnknown.single().startedAt

        assertNotNull(startedAt)
        assertTrue(Duration.between(startedAt, Instant.now()).abs() < Duration.ofMinutes(5), startedAt.toString())
    }

    @Test
    fun `without a clock the store's time is read from the database, and with one from the clock`(): Unit = runBlocking {
        val at = Instant.parse("2026-03-01T10:15:30Z")
        val unreachable = Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, _ ->
            if (method.name == "getConnection") throw SQLException("the database is unreachable")
            throw UnsupportedOperationException(method.name)
        } as DataSource

        assertFailsWith<SQLException> { JdbcExecutionStore(unreachable, dialect, tablePrefix).now() }
        assertEquals(at, JdbcExecutionStore(unreachable, dialect, tablePrefix, Clock.fixed(at, ZoneOffset.UTC)).now())
    }

    @Test
    fun `without a clock the store's time lies between two readings of the database's time`(): Unit = runBlocking {
        val unclocked = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)

        val before = databaseTime()
        val now = unclocked.now()
        val after = databaseTime()

        assertTrue(!before.isAfter(now) && !now.isAfter(after), "$before <= $now <= $after")
    }

    @Test
    fun `stored payloads are versioned json envelopes that name no Kait class`(): Unit = runBlocking {
        var version = jdbcStore.saveRun("r1", RunStatus.Running, buildJsonObject { put("label", "x") }, RunSnapshot.NO_VERSION)
        version = jdbcStore.startStep("r1", StepKey("book", 2), JsonPrimitive("intent"), version)
        jdbcStore.requestApproval("r1", "ap-1", binding("r1"), Instant.now().plusSeconds(600), version)

        fun stored(table: String, state: String, vararg key: String) =
            raw("SELECT $state, payload FROM $tablePrefix$table WHERE run_id = 'r1'").let { it.first to plainText(it.second, table, "payload", *key) }
        val payloads = listOf(stored("runs", "status", "r1"), stored("steps", "state", "r1", "book", "2"), stored("approvals", "state", "r1", "ap-1"))

        assertEquals(listOf("running", "started", "pending"), payloads.map { it.first })
        payloads.forEach { (_, payload) ->
            val root = Json.parseToJsonElement(payload).jsonObject
            assertEquals(1, root.getValue("format").jsonPrimitive.int, payload)
            assertFalse(payload.contains("dev.ryvn.kait"), payload)
        }
        assertEquals("\"intent\"", Json.parseToJsonElement(payloads[1].second).jsonObject.getValue("intent").toString())
    }

    @Test
    fun `run, step and approval rows of an unknown payload format are refused rather than misread`(): Unit = runBlocking {
        val version = jdbcStore.saveRun("r1", RunStatus.Running, JsonPrimitive("ok"), RunSnapshot.NO_VERSION)
        execute(
            "INSERT INTO ${tablePrefix}runs (run_id, version, status, payload) VALUES ('future', 1, 'running', '{\"format\":2,\"state\":{}}')",
        )
        execute(
            "INSERT INTO ${tablePrefix}steps (run_id, step_id, step_version, state, run_version, payload) " +
                "VALUES ('r1', 'book', 1, 'started', $version, '{\"format\":2,\"intent\":{}}')",
        )
        execute(
            "INSERT INTO ${tablePrefix}approvals (run_id, approval_id, state, run_version, payload) " +
                "VALUES ('r1', 'ap-9', 'pending', $version, '{\"state\":\"pending\"}')",
        )

        val run = assertFailsWith<KaitConfigurationException> { jdbcStore.loadRun("future") }
        val listing = assertFailsWith<KaitConfigurationException> { jdbcStore.listResumableRuns(10) }
        val step = assertFailsWith<KaitConfigurationException> { jdbcStore.loadRun("r1") }
        val approval = assertFailsWith<KaitConfigurationException> { jdbcStore.loadApproval("r1", "ap-9") }

        listOf(run, listing, step).forEach { assertTrue(it.message!!.contains("payload format 2"), it.message) }
        assertTrue(approval.message!!.contains("payload format null"), approval.message)
        assertTrue(step.message!!.contains("step 'book' version 1 of run 'r1'"), step.message)
    }

    @Test
    fun `an unknown status or state value is refused rather than guessed`(): Unit = runBlocking {
        execute(
            "INSERT INTO ${tablePrefix}runs (run_id, version, status, payload) VALUES ('paused', 1, 'paused', '{\"format\":1,\"state\":{}}')",
        )
        val version = jdbcStore.saveRun("r1", RunStatus.Running, JsonPrimitive("ok"), RunSnapshot.NO_VERSION)
        execute(
            "INSERT INTO ${tablePrefix}steps (run_id, step_id, step_version, state, run_version, payload) " +
                "VALUES ('r1', 'book', 1, 'maybe', $version, '{\"format\":1,\"intent\":{}}')",
        )

        val status = assertFailsWith<KaitConfigurationException> { jdbcStore.loadRun("paused") }
        val state = assertFailsWith<KaitConfigurationException> { jdbcStore.loadRun("r1") }

        assertTrue(status.message!!.contains("status 'paused'"), status.message)
        assertTrue(state.message!!.contains("state 'maybe'"), state.message)
    }

    @Test
    fun `an approval of a finished run cannot be decided and stays pending`(): Unit = runBlocking {
        var version = jdbcStore.saveRun("r1", RunStatus.Running, JsonPrimitive("waiting"), RunSnapshot.NO_VERSION)
        version = jdbcStore.requestApproval("r1", "ap-1", binding("r1"), Instant.now().plusSeconds(600), version)
        val finished = jdbcStore.saveRun("r1", RunStatus.Finished, JsonPrimitive("done"), version)

        val refused = assertFailsWith<ExecutionConflictException> {
            jdbcStore.decideApproval("r1", "ap-1", approved = true, decidedBy = "manager-bob")
        }

        assertEquals("KAIT-E126", refused.code)
        assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
        assertEquals(finished, refused.actualVersion)
        val loaded = jdbcStore.loadRun("r1")!!
        assertEquals(finished, loaded.run.version)
        assertEquals(ApprovalState.Pending, loaded.approvals.single().state)
        assertNull(loaded.approvals.single().decidedBy)
    }

    @Test
    fun `createSchema records the schema version once and accepts the tables it made`(): Unit = runBlocking {
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()

        assertEquals(listOf("execution" to "7", "execution_reads" to "7", "files" to "1"), rows("SELECT name, version FROM ${tablePrefix}schema ORDER BY name"))
    }

    @Test
    fun `createSchema refuses a table that lacks a column this store writes and creates nothing`(): Unit = runBlocking {
        Database.storeTables.forEach { execute("DROP TABLE IF EXISTS $tablePrefix$it") }
        execute(
            "CREATE TABLE ${tablePrefix}runs (run_id TEXT NOT NULL PRIMARY KEY, version BIGINT NOT NULL, " +
                "status TEXT NOT NULL, payload TEXT NOT NULL)",
        )

        val failure = assertFailsWith<KaitConfigurationException> {
            JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
        }

        assertEquals("KAIT-E217", failure.code)
        assertTrue(failure.message!!.contains("${tablePrefix}runs") && failure.message!!.contains("updated_at"), failure.message)
        assertFalse(tableExists("${tablePrefix}steps"), "createSchema left a table behind after refusing the schema")
        assertFalse(tableExists("${tablePrefix}schema"), "createSchema left the schema marker behind after refusing the schema")
    }

    @Test
    fun `createSchema refuses tables whose schema marker names another version`(): Unit = runBlocking {
        listOf(1, 2).forEach { earlier ->
            execute("UPDATE ${tablePrefix}schema SET version = $earlier WHERE name = 'execution'")

            val failure = assertFailsWith<KaitConfigurationException> {
                JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
            }

            assertEquals("KAIT-E217", failure.code)
            assertTrue(failure.message!!.contains("records schema version $earlier"), failure.message)
            assertTrue(failure.message!!.contains("does not migrate"), failure.message)
        }
    }

    @Test
    fun `createSchema refuses version 3 tables and names migrateSchema, which moves them to version 7 with their rows`(): Unit = runBlocking {
        val expiresAt = Instant.parse("2026-01-05T09:10:00.123Z")
        createVersion3Tables()
        execute("INSERT INTO ${tablePrefix}runs (run_id, version, status, payload) VALUES ('r1', 3, 'waiting', '{\"format\":1,\"state\":{\"label\":\"paused\"}}')")
        execute(
            "INSERT INTO ${tablePrefix}steps (run_id, step_id, step_version, state, run_version, payload) " +
                "VALUES ('r1', 'search', 1, 'completed', 1, '{\"format\":1,\"result\":\"hotel-1\"}'), " +
                "('r1', 'book', 1, 'started', 2, '{\"format\":1,\"intent\":{\"key\":\"order-7\"}}')",
        )
        listOf("ap-1" to 2, "ap-2" to 3).forEach { (approvalId, runVersion) ->
            execute(
                "INSERT INTO ${tablePrefix}approvals (run_id, approval_id, state, run_version, payload) VALUES ('r1', '$approvalId', " +
                    "'pending', $runVersion, '${version3ApprovalPayload(approvalId, expiresAt)}')",
            )
        }

        val refused = assertFailsWith<KaitConfigurationException> { JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema() }
        assertEquals("KAIT-E217", refused.code)
        assertTrue(refused.message!!.contains("records schema version 3") && refused.message!!.contains("migrateSchema"), refused.message)

        val migrating = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)
        migrating.migrateSchema()
        migrating.migrateSchema()
        migrating.createSchema()

        assertEquals(listOf("execution" to "7", "execution_reads" to "7", "files" to "1"), rows("SELECT name, version FROM ${tablePrefix}schema ORDER BY name"))
        assertEquals(listOf("legacy" to "1"), rows("SELECT mode, created FROM ${tablePrefix}run_leases WHERE run_id = 'r1'"))
        assertEquals(listOf("legacyPrefixMissing" to "0"), rows("SELECT coverage, sealed FROM ${tablePrefix}run_record_heads WHERE run_id = 'r1'"))
        val loaded = migrating.loadRun("r1")!!
        val state = buildJsonObject { put("label", "paused") }
        assertEquals(RunSnapshot("r1", RunStatus.Waiting, state, 3), loaded.run)
        val (search, book) = loaded.steps
        assertEquals(StepRecord.Completed(StepKey("search", 1), null, JsonPrimitive("hotel-1"), 1), search)
        val intent = buildJsonObject { put("key", "order-7") }
        assertEquals(StepRecord.Started(StepKey("book", 1), intent, 2), assertIs<StepRecord.Started>(book).withStartedAt(null))
        assertEquals(2, loaded.steps.size)
        assertEquals(listOf("ap-1", "ap-2"), loaded.approvals.map { it.approvalId })
        assertEquals(binding("r1"), loaded.approvals.first().binding)
        assertEquals(expiresAt, loaded.approvals.first().expiresAt)
        assertEquals(
            listOf("acme" to "alice", "acme" to "alice"),
            rows("SELECT tenant, principal FROM ${tablePrefix}approvals ORDER BY approval_id"),
        )
        assertEquals(
            listOf(expiresAt.toEpochMilli().toString()),
            rows("SELECT DISTINCT expires_at, run_id FROM ${tablePrefix}approvals").map { it.first },
        )
        val references = rows("SELECT reference, approval_id FROM ${tablePrefix}approvals").map { it.first }
        assertEquals(2, references.toSet().size)
        references.forEach { reference ->
            assertEquals(32, java.util.Base64.getUrlDecoder().decode(reference).size, reference)
            listOf("alice", "acme").forEach { assertFalse(reference.contains(it), "$reference names $it") }
        }
    }

    @Test
    fun `migrateSchema refuses tables of a version it has no migration from and changes nothing`(): Unit = runBlocking {
        execute("UPDATE ${tablePrefix}schema SET version = 2 WHERE name = 'execution'")

        val failure = assertFailsWith<KaitConfigurationException> { JdbcExecutionStore(newDataSource(), dialect, tablePrefix).migrateSchema() }

        assertEquals("KAIT-E217", failure.code)
        assertTrue(failure.message!!.contains("records schema version 2"), failure.message)
        assertEquals(listOf("execution" to "2", "execution_reads" to "7", "files" to "1"), rows("SELECT name, version FROM ${tablePrefix}schema ORDER BY name"))
    }

    @Test
    fun `a requested approval writes the columns that list it and the reference that names it`(): Unit = runBlocking {
        val expiresAt = Instant.now().plusSeconds(600)
        var version = jdbcStore.saveRun("r1", RunStatus.Running, JsonPrimitive("waiting"), RunSnapshot.NO_VERSION)
        version = jdbcStore.requestApproval("r1", "ap-1", binding("r1"), expiresAt, version)
        jdbcStore.requestApproval("r1", "ap-2", binding("r1").withTenant("globex").withPrincipal("bob"), expiresAt, version)

        assertEquals(
            listOf("acme" to "alice", "globex" to "bob"),
            rows("SELECT tenant, principal FROM ${tablePrefix}approvals ORDER BY approval_id"),
        )
        assertEquals(
            listOf(expiresAt.toEpochMilli().toString()),
            rows("SELECT DISTINCT expires_at, run_id FROM ${tablePrefix}approvals").map { it.first },
        )
        assertEquals(2, rows("SELECT reference, approval_id FROM ${tablePrefix}approvals").map { it.first }.toSet().size)
    }

    @Test
    fun `createSchema refuses a version 2 approvals table, which has no request order, and creates nothing`(): Unit = runBlocking {
        Database.storeTables.forEach { execute("DROP TABLE IF EXISTS $tablePrefix$it") }
        execute(
            "CREATE TABLE ${tablePrefix}approvals (run_id TEXT NOT NULL, approval_id TEXT NOT NULL, state TEXT NOT NULL, " +
                "payload TEXT NOT NULL, decided_by TEXT, decided_at TEXT, " +
                "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (run_id, approval_id))",
        )

        val failure = assertFailsWith<KaitConfigurationException> {
            JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
        }

        assertEquals("KAIT-E217", failure.code)
        assertTrue(failure.message!!.contains("${tablePrefix}approvals") && failure.message!!.contains("run_version"), failure.message)
        assertFalse(tableExists("${tablePrefix}runs"), "createSchema left a table behind after refusing the schema")
        assertFalse(tableExists("${tablePrefix}schema"), "createSchema left the schema marker behind after refusing the schema")
    }

    private fun binding(runId: String) = ApprovalBinding(runId, StepKey("book", 2), "create_booking", "sha256:00", "alice", "acme", "quote@1")

    private fun version3ApprovalPayload(approvalId: String, expiresAt: Instant): String =
        "{\"format\":1,\"stepId\":\"book\",\"stepVersion\":2,\"toolName\":\"create_booking\",\"argumentsHash\":\"sha256:00\"," +
            "\"principal\":\"alice\",\"tenant\":\"acme\",\"domainVersion\":\"quote@1\",\"expiresAt\":\"$expiresAt\",\"note\":\"$approvalId\"}"

    /** The tables and marker of schema version 3, as created before the migration, in place of the ones this store made. */
    private fun createVersion3Tables() {
        val integer = if (dialect == JdbcDialect.Sqlite) "INTEGER" else "BIGINT"
        val timestamp = if (dialect == JdbcDialect.Sqlite) "TEXT" else "TIMESTAMP WITH TIME ZONE"
        Database.storeTables.forEach { execute("DROP TABLE IF EXISTS $tablePrefix$it") }
        execute(
            "CREATE TABLE ${tablePrefix}runs (run_id TEXT NOT NULL PRIMARY KEY, version $integer NOT NULL, status TEXT NOT NULL, " +
                "payload TEXT NOT NULL, updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        )
        execute(
            "CREATE TABLE ${tablePrefix}steps (run_id TEXT NOT NULL, step_id TEXT NOT NULL, step_version INTEGER NOT NULL, " +
                "state TEXT NOT NULL, run_version $integer NOT NULL, payload TEXT NOT NULL, " +
                "updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (run_id, step_id, step_version))",
        )
        execute(
            "CREATE TABLE ${tablePrefix}approvals (run_id TEXT NOT NULL, approval_id TEXT NOT NULL, state TEXT NOT NULL, " +
                "run_version $integer NOT NULL, payload TEXT NOT NULL, decided_by TEXT, decided_at TEXT, " +
                "updated_at $timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (run_id, approval_id))",
        )
        execute("CREATE TABLE ${tablePrefix}schema (name TEXT NOT NULL PRIMARY KEY, version INTEGER NOT NULL)")
        execute("INSERT INTO ${tablePrefix}schema (name, version) VALUES ('execution', 3)")
    }

    private fun databaseTime(): Instant =
        rawSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                when (dialect) {
                    JdbcDialect.PostgreSql -> statement.executeQuery("SELECT CURRENT_TIMESTAMP").use { row ->
                        check(row.next())
                        row.getObject(1, OffsetDateTime::class.java).toInstant()
                    }
                    JdbcDialect.Sqlite -> statement.executeQuery("SELECT strftime('%Y-%m-%dT%H:%M:%fZ', 'now')").use { row ->
                        check(row.next())
                        Instant.parse(row.getString(1))
                    }
                }
            }
        }

    private fun execute(sql: String) {
        rawSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun rows(sql: String): List<Pair<String, String>> =
        rawSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { row ->
                    buildList { while (row.next()) add(row.getString(1) to row.getString(2)) }
                }
            }
        }

    private fun tableExists(table: String): Boolean =
        try {
            rawSource.connection.use { connection -> connection.createStatement().use { it.executeQuery("SELECT 1 FROM $table WHERE 1 = 0").close() } }
            true
        } catch (missing: SQLException) {
            false
        }

    private fun raw(sql: String): Pair<String, String> =
        rawSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { row ->
                    check(row.next()) { "no row for $sql" }
                    row.getString(1) to row.getString(2)
                }
            }
        }
}
