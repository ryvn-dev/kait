@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.records.RunRecordsReplayExtension
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
data class StorePayment(val order: String)

/**
 * A database that fails in one call of a turn, by losing the connection or in any other way: the store names the
 * failure by its own exception with the driver's as the cause, and the turn keeps its state, so a resume ends it.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcTurnStoreFailureTest {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val step = StepKey("tool-call:0:0", 0)
    private val payments = AtomicInteger()

    private val failures = listOf(
        "connection lost" to { SQLException("An I/O error occurred while sending to the backend.", "08006") },
        "disk full" to { SQLException("could not extend file: No space left on device", "53100") },
    )

    @BeforeEach
    fun createTables() = runTest {
        prepareStorage()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    // Store calls run on the test's scheduler, so virtual time does not move while the database answers.
    private fun TestScope.store(source: DataSource, clock: Clock? = null): JdbcExecutionStore =
        JdbcExecutionStore(source, dialect, tablePrefix, clock = clock, dispatcher = StandardTestDispatcher(testScheduler))
            .also { RunRecordsReplayExtension.advance = testScheduler::runCurrent }

    private fun agent(store: ExecutionStore, beforePaying: suspend () -> Unit = {}): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))))
            }
        }
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<StorePayment>("pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { input, _, _ ->
                payments.incrementAndGet()
                "paid ${input.order}"
            }
        }
        middleware { wrapToolCall { request, handler -> beforePaying(); handler(request) } }
    }

    @Test
    fun `every call for one run names a failed database with the store's exception and the driver's as its cause`() = runTest {
        val clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC)
        val state = JsonObject(emptyMap())
        val pay = StepKey("pay", 1)
        val event = buildJsonObject {
            put("v", 1)
            put("kind", "model.started")
            putJsonObject("data") { put("call", UUID.randomUUID().toString()); put("step", 0) }
            putJsonObject("refs") {}
        }
        val binding = ApprovalBinding("r1", pay, "pay", "digest", "sam", "acme", "order@1")
        val calls = listOf<Triple<String, StepKey?, suspend (JdbcExecutionStore) -> Unit>>(
            Triple("loadRun", null) { it.loadRun("r1") },
            Triple("saveRun", null) { it.saveRun("r1", RunStatus.Running, state, RunSnapshot.NO_VERSION) },
            Triple("startStep", null) { it.startStep("r1", pay, state, 1) },
            Triple("completeStep", pay) { it.completeStep("r1", pay, state, 1) },
            Triple("failStep", pay) { it.failStep("r1", pay, state, 1) },
            Triple("requestApproval", null) { it.requestApproval("r1", "a1", binding, clock.instant().plusSeconds(60), 1) },
            Triple("decideApproval", null) { it.decideApproval("r1", "a1", true, "manager-ann") },
            Triple("loadApproval", null) { it.loadApproval("r1", "a1") },
            Triple("approvalReference", null) { it.approvalReference("r1", "a1") },
            Triple("checkRunLease", null) { it.checkRunLease("r1") },
            Triple("runRecord", null) { it.runRecord("r1") },
            Triple("appendRunEvent", null) { it.appendRunEvent("r1", UUID.randomUUID().toString(), event) },
        )
        for ((kind, failure) in failures) {
            for ((name, recorded, call) in calls) {
                val watched = WatchedDataSource(newDataSource())
                watched.before = { _, _ -> throw failure() }

                val thrown = runCatching { call(store(watched.dataSource, clock)) }.exceptionOrNull()

                val named = assertIs<StoreConnectionException>(thrown, "$kind in $name: $thrown")
                assertEquals("r1", named.runId, name)
                assertEquals(recorded, named.step, name)
                assertEquals(failure().sqlState, assertIs<SQLException>(named.cause, name).sqlState, name)
                assertEquals(kind == "connection lost", "connection was lost" in named.message!!, named.message)
                // Only the calls that change nothing when repeated may say so.
                val repeatable = name in setOf("completeStep", "failStep", "appendRunEvent")
                val changes = name in setOf("saveRun", "startStep", "requestApproval", "decideApproval")
                assertEquals(repeatable, "Make the same call again" in named.message!!, "$name: ${named.message}")
                assertEquals(changes, "Load the run before changing it again" in named.message!!, "$name: ${named.message}")
            }
        }
    }

    @Test
    fun `a write whose start was committed before the connection was lost is asked for once, runs nothing and is reported unknown`() = runTest {
        val watched = WatchedDataSource(newDataSource())
        val starts = AtomicInteger()
        val commits = AtomicInteger()
        watched.before = { _, statement -> if (statement.startsWith("INSERT INTO ${tablePrefix}steps")) starts.incrementAndGet() }
        watched.after = { _, statement ->
            if (starts.get() == 1 && statement == WatchedDataSource.COMMIT && commits.getAndIncrement() == 0) {
                throw SQLException("An I/O error occurred while sending to the backend.", "08006")
            }
        }

        val thrown = runCatching { agent(store(watched.dataSource)).start("Pay order-7", Unit, "r1", owner = null) }.exceptionOrNull()

        assertIs<StoreConnectionException>(thrown, "$thrown")
        assertEquals(1, starts.get())
        assertEquals(0, payments.get())
        val kept = store(newDataSource())
        assertIs<StepRecord.Started>(kept.loadRun("r1")!!.stepRecord(step))
        assertEquals(RunStatus.Running, kept.loadRun("r1")!!.run.status)
        val running = runCatching { agent(kept).resume("r1", Unit, owner = null) }.exceptionOrNull()
        assertEquals(ExecutionConflictReason.StepRunning, assertIs<ExecutionConflictException>(running).reason)
        val later = store(newDataSource(), Clock.fixed(Instant.now().plusSeconds(3600), ZoneOffset.UTC))
        val unknown = runCatching { agent(later).resume("r1", Unit, owner = null) }.exceptionOrNull()
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(unknown).reason)
        assertEquals(0, payments.get())
    }

    @Test
    fun `a worker cancelled as the database refuses its start ends cancelled and leaves the call to the worker that made it`() = runBlocking<Unit> {
        val kept = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)
        val watched = WatchedDataSource(newDataSource())
        var refused = 0
        var end: Throwable? = null

        launch {
            val worker = currentCoroutineContext().job
            // A store without leases: only a turn that has none can be overtaken while its worker is at work.
            val overtaken = agent(object : RunRecords by JdbcExecutionStore(watched.dataSource, dialect, tablePrefix) {}) {
                assertIs<Turn.Completed>(agent(kept).resume("r1", Unit, owner = null))
                watched.before = { _, statement ->
                    if (statement.startsWith("UPDATE ${tablePrefix}runs")) {
                        refused++
                        worker.cancel()
                    }
                }
            }
            end = runCatching { overtaken.start("Pay order-7", Unit, "r1", owner = null) }.exceptionOrNull()
        }.join()

        assertEquals(1, refused, "the start is asked for once")
        assertIs<CancellationException>(end)
        assertEquals(1, payments.get())
        val events = kept.runRecord("r1").getValue("events").jsonArray.map { it.jsonObject }
        assertEquals(2, events.count { it.getValue("kind").jsonPrimitive.content == "tool.proposed" }, "both workers proposed the call")
        assertEquals(listOf("Completed"), events.mapNotNull { it["outcome"]?.jsonPrimitive?.content }, "one of them ended it")
    }

    @Test
    fun `a turn whose database fails in one call keeps its state, and a resume completes it and pays once`() = runTest {
        val save = "UPDATE ${tablePrefix}runs SET version = ?, status = ?"
        val points = mapOf("the save after the step" to save, "the start of the step" to "INSERT INTO ${tablePrefix}steps", "the acknowledged save" to save)
        for ((kind, failure) in failures) {
            for ((point, sql) in points) {
                val runId = "$kind at $point"
                payments.set(0)
                val watched = WatchedDataSource(newDataSource())
                val fired = AtomicInteger()
                var saved = false
                watched.before = { _, statement ->
                    val due = if (sql == save) payments.get() == 1 && statement.startsWith(save) else statement.startsWith(sql)
                    if (due && point == "the acknowledged save") saved = true
                    else if (due && fired.compareAndSet(0, 1)) throw failure()
                }
                watched.after = { _, statement ->
                    if (saved && statement == WatchedDataSource.COMMIT && fired.compareAndSet(0, 1)) throw failure()
                }

                val thrown = runCatching { agent(store(watched.dataSource)).start("Pay order-7", Unit, runId, owner = null) }.exceptionOrNull()

                assertIs<StoreConnectionException>(thrown, "$runId: $thrown")
                assertEquals(1, fired.get(), runId)
                val kept = store(newDataSource())
                assertEquals(RunStatus.Running, kept.loadRun(runId)!!.run.status, runId)

                val turn = assertIs<Turn.Completed>(agent(kept).resume(runId, Unit, owner = null), runId)

                assertEquals("done", turn.result.text, runId)
                assertEquals(1, payments.get(), runId)
                val ended = kept.loadRun(runId)!!
                assertEquals(RunStatus.Finished, ended.run.status, runId)
                assertTrue(ended.steps.all { it is StepRecord.Completed && it.step == step }, runId)
            }
        }
    }
}

class SqliteTurnStoreFailureTest : JdbcTurnStoreFailureTest() {
    private val directory: File = Files.createTempDirectory("kait-turn-store-failure").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresTurnStoreFailureTest : JdbcTurnStoreFailureTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_f") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL turn store failure tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
