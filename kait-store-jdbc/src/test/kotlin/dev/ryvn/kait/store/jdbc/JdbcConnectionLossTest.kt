@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.records.RunRecordsReplayExtension
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
data class LossyPayment(val order: String)

/**
 * The outcome of a durable step or an approved call recorded over a connection that is lost while it is written: the
 * runtime writes it again on a new connection, and says so when no connection comes back.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcConnectionLossTest {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    /** Where a transaction loses its connection; the last three are in the transaction that writes a step's outcome. */
    protected enum class Cut { Connect, EventWrite, StepWrite, StepCommit, StepAcknowledged }

    /** A data source that loses its connection at a chosen point, a chosen number of times, once told to. */
    protected inner class FlakyDatabase(source: DataSource) {
        private val watched = WatchedDataSource(source)

        @Volatile
        private var cut: Cut? = null

        private val left = AtomicInteger()

        @Volatile
        private var stepWritten = false

        private var failure: (Connection?) -> SQLException = { reset() }

        val losses = AtomicInteger()

        val dataSource: DataSource = object : DataSource by watched.dataSource {
            override fun getConnection(): Connection {
                if (cut == Cut.Connect && left.getAndDecrement() > 0) {
                    losses.incrementAndGet()
                    throw SQLTransientConnectionException("no connection available within the timeout")
                }
                return watched.dataSource.connection
            }
        }

        init {
            watched.before = { connection, sql ->
                when {
                    sql == WatchedDataSource.COMMIT -> if (stepWritten) loseAt(Cut.StepCommit, connection)
                    sql.startsWith("UPDATE ${tablePrefix}steps") -> loseAt(Cut.StepWrite, connection)
                    sql.startsWith("INSERT INTO ${tablePrefix}run_record_events") -> loseAt(Cut.EventWrite, connection)
                }
            }
            watched.after = { connection, sql ->
                when {
                    sql == WatchedDataSource.COMMIT -> if (stepWritten) loseAt(Cut.StepAcknowledged, connection)
                    sql == WatchedDataSource.CLOSE -> stepWritten = false
                    sql.startsWith("UPDATE ${tablePrefix}steps") -> stepWritten = true
                }
            }
        }

        fun lose(at: Cut, times: Int = 1, failure: (Connection?) -> SQLException = { reset() }) {
            this.failure = failure
            left.set(times)
            cut = at
        }

        private fun loseAt(point: Cut, connection: Connection) {
            if (cut != point || left.getAndDecrement() <= 0) return
            losses.incrementAndGet()
            throw failure(connection).also { runCatching { connection.close() } }
        }
    }

    private fun reset(): SQLException = SQLException("An I/O error occurred while sending to the backend.", "08006")

    private val blocks = AtomicInteger()
    private val payments = AtomicInteger()
    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val pay = StepKey("pay", 1)
    private val arguments = buildJsonObject { put("order", "order-7") }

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
    private fun TestScope.store(source: DataSource): JdbcExecutionStore =
        JdbcExecutionStore(source, dialect, tablePrefix, dispatcher = StandardTestDispatcher(testScheduler))
            .also { RunRecordsReplayExtension.advance = testScheduler::runCurrent }

    private fun agent(store: JdbcExecutionStore, vararg steps: FakeStep, whilePaying: () -> Unit = {}): Agent<Unit> = createAgent<Unit> {
        model = FakeModel.ofSteps(*steps)
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<LossyPayment>(
                "pay_order", "Pays an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
                approval = requireApproval(
                    principal = { _, _ -> owner.principal },
                    tenant = { _, _ -> owner.tenant },
                    domainVersion = { _, _ -> "order@1" },
                    approvers = { _, by -> by.startsWith("manager") },
                    expiresIn = 30.minutes,
                ),
            ) { input, _, _ ->
                payments.incrementAndGet()
                whilePaying()
                "paid ${input.order}"
            }
        }
    }

    private suspend fun JdbcExecutionStore.kinds(runId: String): List<String> =
        runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }

    private suspend fun JdbcExecutionStore.next(runId: String): String =
        (runRecord(runId)["summary"] as JsonObject)["next"]!!.jsonPrimitive.content

    @Test
    fun `a durable step's result is recorded once although the connection is lost while it is written`() = runTest {
        for (cut in listOf(Cut.Connect, Cut.StepWrite, Cut.StepCommit, Cut.StepAcknowledged)) {
            val flaky = FlakyDatabase(newDataSource())
            val store = store(flaky.dataSource)
            val runId = "completed-$cut"
            blocks.set(0)
            suspend fun pay(): String = agent(store).runScope(store, runId, Unit) {
                durableStep<String>("pay", 1, boundTo = "order-7") {
                    blocks.incrementAndGet()
                    flaky.lose(cut)
                    "paid"
                }
            }

            assertEquals("paid", pay(), "$cut")
            assertEquals(1, flaky.losses.get(), "$cut")
            assertIs<StepRecord.Completed>(store.loadRun(runId)!!.stepRecord(pay), "$cut")
            assertEquals(1, store.kinds(runId).count { it == "step.completed" }, "$cut")
            assertEquals("paid", pay(), "$cut")
            assertEquals(1, blocks.get(), "$cut: a recorded step is not run again")
        }
    }

    @Test
    fun `a durable step's failure is recorded although the connection is lost while it is written`() = runTest {
        for (cut in listOf(Cut.StepWrite, Cut.StepCommit, Cut.StepAcknowledged)) {
            val flaky = FlakyDatabase(newDataSource())
            val store = store(flaky.dataSource)
            val thrown = runCatching {
                agent(store).runScope(store, "failed-$cut", Unit) {
                    durableStep<String>("pay", 1, boundTo = "order-7") {
                        flaky.lose(cut)
                        throw ToolException("pay", "the card was declined")
                    }
                }
            }.exceptionOrNull()

            assertIs<ToolException>(thrown, "$cut")
            assertEquals(1, flaky.losses.get(), "$cut")
            assertIs<StepRecord.Failed>(store.loadRun("failed-$cut")!!.stepRecord(pay), "$cut")
        }
    }

    @Test
    fun `an approved call's result is recorded although the connection is lost after its handler returned`() = runTest {
        for (cut in listOf(Cut.EventWrite, Cut.StepWrite, Cut.StepCommit, Cut.StepAcknowledged)) {
            val flaky = FlakyDatabase(newDataSource())
            val store = store(flaky.dataSource)
            val runId = "approved-$cut"
            payments.set(0)
            val paying = agent(store) { flaky.lose(cut) }
            suspend fun pay(): ApprovalCall = paying.runScope(store, runId, Unit) {
                callAfterApproval("pay", 1, "pay_order", arguments, "sam", "acme", "order@1", Instant.now().plusSeconds(1800))
            }
            val waiting = assertIs<ApprovalCall.Waiting>(pay())
            store.decideApproval(runId, waiting.approval.approvalId, true, "manager-ann")

            val done = assertIs<ApprovalCall.Done>(pay(), "$cut")

            assertEquals(ToolCallOutcome.Completed, done.result.outcome, "$cut: ${done.result.text}")
            assertEquals("paid order-7", done.result.text, "$cut")
            assertEquals(1, flaky.losses.get(), "$cut")
            assertIs<StepRecord.Completed>(store.loadRun(runId)!!.stepRecord(pay), "$cut")
            assertEquals("paid order-7", assertIs<ApprovalCall.Done>(pay()).result.text, "$cut")
            assertEquals(1, payments.get(), "$cut")
        }
    }

    @Test
    fun `a turn's write is recorded and the turn completes although the connection is lost after its handler returned`() = runTest {
        for (cut in listOf(Cut.EventWrite, Cut.StepWrite, Cut.StepAcknowledged)) {
            val flaky = FlakyDatabase(newDataSource())
            val store = store(flaky.dataSource)
            val runId = "turn-$cut"
            payments.set(0)
            val paying = agent(store, FakeStep.toolCall("pay_order", arguments), FakeStep.reply("Paid.")) { flaky.lose(cut) }
            val paused = assertIs<Turn.AwaitingApproval>(paying.start("Pay order-7", Unit, runId, owner = owner))
            val decision = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-ann")

            val turn = paying.resume(runId, Unit, owner, decision)

            assertIs<Turn.Completed>(turn, "$cut")
            assertEquals(1, flaky.losses.get(), "$cut")
            assertEquals(1, payments.get(), "$cut")
            assertEquals(RunStatus.Finished, store.loadRun(runId)!!.run.status, "$cut")
        }
    }

    @Test
    fun `an outcome no connection takes in three tries is KAIT-E143 naming the run and step, and the step stays started`() = runTest {
        val flaky = FlakyDatabase(newDataSource())
        val store = store(flaky.dataSource)
        val thrown = runCatching {
            agent(store).runScope(store, "run-lost", Unit) {
                durableStep<String>("pay", 1, boundTo = "order-7") {
                    blocks.incrementAndGet()
                    flaky.lose(Cut.StepWrite, times = 3)
                    "paid"
                }
            }
        }.exceptionOrNull()

        val lost = assertIs<KaitException>(thrown, "$thrown")
        assertEquals("KAIT-E143", lost.code)
        assertTrue("'pay' version 1 of run 'run-lost'" in lost.message!!, lost.message)
        assertTrue("3 tries" in lost.message!!, lost.message)
        assertTrue("recorded nowhere" in lost.message!!, lost.message)
        assertEquals("08006", assertIs<SQLException>(lost.cause).sqlState)
        assertEquals(3, flaky.losses.get())
        assertIs<StepRecord.Started>(store.loadRun("run-lost")!!.stepRecord(pay))
        assertEquals("reconcile", store.next("run-lost"))
        assertEquals(1, blocks.get())
    }

    @Test
    fun `a failure no connection takes is thrown as it was, with the unrecorded outcome suppressed into it`() = runTest {
        val flaky = FlakyDatabase(newDataSource())
        val store = store(flaky.dataSource)
        val declined = ToolException("pay", "the card was declined")
        val thrown = runCatching {
            agent(store).runScope(store, "declined-lost", Unit) {
                durableStep<String>("pay", 1, boundTo = "order-7") {
                    flaky.lose(Cut.StepWrite, times = 3)
                    throw declined
                }
            }
        }.exceptionOrNull()

        assertIs<ToolException>(thrown)
        assertNotNull(thrown.suppressed.firstOrNull { (it as? KaitException)?.code == "KAIT-E143" }, thrown.suppressed.toList().toString())
        assertIs<StepRecord.Started>(store.loadRun("declined-lost")!!.stepRecord(pay))
    }

    @Test
    fun `an approved call whose result no connection takes is KAIT-E143, and it is never paid again`() = runTest {
        val flaky = FlakyDatabase(newDataSource())
        val store = store(flaky.dataSource)
        val paying = agent(store) { flaky.lose(Cut.StepWrite, times = 3) }
        suspend fun pay(): ApprovalCall = paying.runScope(store, "approved-lost", Unit) {
            callAfterApproval("pay", 1, "pay_order", arguments, "sam", "acme", "order@1", Instant.now().plusSeconds(1800))
        }
        val waiting = assertIs<ApprovalCall.Waiting>(pay())
        store.decideApproval("approved-lost", waiting.approval.approvalId, true, "manager-ann")

        val lost = assertIs<KaitException>(runCatching { pay() }.exceptionOrNull())

        assertEquals("KAIT-E143", lost.code)
        assertTrue("'pay' version 1 of run 'approved-lost'" in lost.message!!, lost.message)
        assertIs<StepRecord.Started>(store.loadRun("approved-lost")!!.stepRecord(pay))
        assertTrue(runCatching { pay() }.isFailure)
        assertEquals(1, payments.get())
    }

    @Test
    fun `an outcome the database cannot take for another reason is KAIT-E143 too, and the step stays started`() = runTest {
        val flaky = FlakyDatabase(newDataSource())
        val store = store(flaky.dataSource)
        val full = SQLException("could not extend file: No space left on device", "53100")
        val thrown = runCatching {
            agent(store).runScope(store, "disk-full", Unit) {
                durableStep<String>("pay", 1, boundTo = "order-7") {
                    flaky.lose(Cut.StepWrite, times = 3) { full }
                    "paid"
                }
            }
        }.exceptionOrNull()

        val failed = assertIs<StoreConnectionException>(thrown, "$thrown")
        assertEquals(pay, failed.step)
        assertEquals("53100", assertIs<SQLException>(failed.cause).sqlState)
        assertFalse("createSchema" in failed.message!!, failed.message)
        assertEquals(3, flaky.losses.get())
        assertIs<StepRecord.Started>(store.loadRun("disk-full")!!.stepRecord(pay))
    }

    @Test
    fun `a store whose tables were never created is KAIT-E143 naming createSchema, for a read and for a change`() = runTest {
        val store = JdbcExecutionStore(newDataSource(), dialect, "${tablePrefix}none_", dispatcher = StandardTestDispatcher(testScheduler))

        val read = assertIs<StoreConnectionException>(runCatching { store.loadRun("no-tables") }.exceptionOrNull())
        val changed = assertIs<StoreConnectionException>(
            runCatching { store.saveRun("no-tables", RunStatus.Running, buildJsonObject { }, 0) }.exceptionOrNull(),
        )

        for (failed in listOf(read, changed)) {
            assertTrue(
                failed.message!!.startsWith(
                    "KAIT-E143: The database lacks a table of the execution store. Call createSchema() on the store at start-up",
                ),
                failed.message,
            )
            assertIs<SQLException>(failed.cause)
        }
    }

    @Test
    fun `the store takes an identical outcome again and keeps one record of it`() = runTest {
        val store = store(newDataSource())
        val created = store.saveRun("repeat", RunStatus.Running, buildJsonObject { }, 0)
        val started = store.startStep("repeat", pay, buildJsonObject { put("step", "pay") }, created)
        val result = buildJsonObject { put("v", 1); put("result", "paid") }
        val completed = store.completeStep("repeat", pay, result, started)
        val events = store.kinds("repeat")

        assertEquals(completed, store.completeStep("repeat", pay, result, started))
        assertEquals(completed, store.loadRun("repeat")!!.run.version)
        assertEquals(events, store.kinds("repeat"))
    }
}

class SqliteConnectionLossTest : JdbcConnectionLossTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-connection-loss").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresConnectionLossTest : JdbcConnectionLossTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_c") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL connection loss tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }

    @Test
    fun `a result is recorded although the server ends the session that writes it`() = runTest {
        val watched = WatchedDataSource(newDataSource())
        val store = JdbcExecutionStore(watched.dataSource, dialect, tablePrefix, dispatcher = StandardTestDispatcher(testScheduler))
        RunRecordsReplayExtension.advance = testScheduler::runCurrent
        val ended = AtomicInteger()
        val agent = createAgent<Unit> { model = FakeModel.scripted("unused") }

        val paid = agent.runScope(store, "terminated", Unit) {
            durableStep<String>("pay", 1, boundTo = "order-7") {
                watched.before = { connection, sql ->
                    if (sql.startsWith("UPDATE ${tablePrefix}steps") && ended.compareAndSet(0, 1)) {
                        val session = connection.unwrap(org.postgresql.PGConnection::class.java).backendPID
                        PostgresTestDatabase.execute("SELECT pg_terminate_backend($session)")
                    }
                }
                "paid"
            }
        }

        assertEquals("paid", paid)
        assertEquals(1, ended.get())
        assertIs<StepRecord.Completed>(store.loadRun("terminated")!!.stepRecord(StepKey("pay", 1)))
    }
}
