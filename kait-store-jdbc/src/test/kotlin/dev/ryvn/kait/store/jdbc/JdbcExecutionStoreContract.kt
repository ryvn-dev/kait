@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.test.ExecutionStoreContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `stored payloads are versioned json envelopes that name no Kait class`(): Unit = runBlocking {
        var version = jdbcStore.saveRun("r1", RunStatus.Running, buildJsonObject { put("label", "x") }, RunSnapshot.NO_VERSION)
        version = jdbcStore.startStep("r1", StepKey("book", 2), JsonPrimitive("intent"), version)
        jdbcStore.requestApproval("r1", "ap-1", binding("r1"), Instant.now().plusSeconds(600), version)

        val payloads = listOf(
            raw("SELECT status, payload FROM ${tablePrefix}runs WHERE run_id = 'r1'"),
            raw("SELECT state, payload FROM ${tablePrefix}steps WHERE run_id = 'r1'"),
            raw("SELECT state, payload FROM ${tablePrefix}approvals WHERE run_id = 'r1'"),
        )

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
            "INSERT INTO ${tablePrefix}approvals (run_id, approval_id, state, payload) VALUES ('r1', 'ap-9', 'pending', '{\"state\":\"pending\"}')",
        )

        val run = assertFailsWith<IllegalStateException> { jdbcStore.loadRun("future") }
        val listing = assertFailsWith<IllegalStateException> { jdbcStore.listResumableRuns(10) }
        val step = assertFailsWith<IllegalStateException> { jdbcStore.loadRun("r1") }
        val approval = assertFailsWith<IllegalStateException> { jdbcStore.loadApproval("r1", "ap-9") }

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

        val status = assertFailsWith<IllegalStateException> { jdbcStore.loadRun("paused") }
        val state = assertFailsWith<IllegalStateException> { jdbcStore.loadRun("r1") }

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

    private fun binding(runId: String) = ApprovalBinding(runId, StepKey("book", 2), "create_booking", "sha256:00", "alice", "acme", "quote@1")

    private fun execute(sql: String) {
        rawSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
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
