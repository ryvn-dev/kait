@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.resume
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.start
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class PaidOrder(val order: String)

/** What deleteFinishedRuns removes, what it leaves, and in which order and portions it goes. */
abstract class JdbcFinishedRunsTest {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val empty = JsonObject(emptyMap())
    private val book = StepKey("book", 1)
    private val march: Instant = Instant.parse("2026-03-01T12:00:00Z")

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        store().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun store(source: DataSource = newDataSource(), clock: Clock? = null) = JdbcExecutionStore(source, dialect, tablePrefix, clock)

    /** The tables that hold rows of a run, read from the schema, so that a table added later is covered. */
    private fun runTables(): List<String> =
        store().schema.filter { "CREATE TABLE" in it && "run_id" in it }
            .map { Regex("IF NOT EXISTS (\\S+)").find(it)!!.groupValues[1] }

    private fun rows(runId: String): Map<String, Int> = runTables().associateWith { table ->
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM $table WHERE run_id = '$runId'").use { row ->
                    row.next()
                    row.getInt(1)
                }
            }
        }
    }

    /** Moves the last change of [runId] to [at], as the database would have written it then. */
    private fun changedAt(runId: String, at: Instant) {
        val text = at.toString().replace("T", " ").removeSuffix("Z")
        val value = if (dialect == JdbcDialect.Sqlite) "'$text'" else "TIMESTAMP WITH TIME ZONE '$text+00'"
        newDataSource().connection.use { connection ->
            connection.createStatement().use {
                val update = "UPDATE ${tablePrefix}runs SET updated_at = $value WHERE run_id = '$runId'"
                assertEquals(1, it.executeUpdate(update))
            }
        }
    }

    private suspend fun run(runId: String, status: RunStatus = RunStatus.Finished, at: Instant = march) {
        store().saveRun(runId, status, empty, RunSnapshot.NO_VERSION)
        changedAt(runId, at)
    }

    /** A leased run with a row in every table: a completed step, a decided approval and a file. */
    private suspend fun fullRun(runId: String, status: RunStatus) {
        val store = store()
        store.withRunLease(runId) {
            var version = store.saveRun(runId, RunStatus.Running, empty, RunSnapshot.NO_VERSION)
            version = store.startStep(runId, book, empty, version)
            version = store.completeStep(runId, book, JsonPrimitive("H-42"), version)
            val binding = ApprovalBinding(runId, StepKey("pay", 1), "pay", "sha256:00", "sam", "acme", "rates@1")
            version = store.requestApproval(runId, "approval-1", binding, Instant.now().plusSeconds(600), version)
            store.decideApproval(runId, "approval-1", true, "manager-ann")
            store.saveRun(runId, status, empty, version)
        }
        val bytes = "a file of $runId".toByteArray()
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        store.fileStore.save(runId, dev.ryvn.kait.FileContentPart(id, bytes.size.toLong(), "text/plain")) { bytes.inputStream() }
        changedAt(runId, march)
    }

    @Test
    fun `a finished run goes from every table and an unfinished one of the same age stays whole`(): Unit = runBlocking {
        fullRun("finished", RunStatus.Finished)
        fullRun("running", RunStatus.Running)
        fullRun("waiting", RunStatus.Waiting)
        val unfinished = listOf("running", "waiting").map(::rows)
        for (counts in unfinished + rows("finished")) {
            assertTrue(counts.size == 9 && counts.values.all { it > 0 }, "$counts")
        }

        assertEquals(1, store().deleteFinishedRuns(march.plusSeconds(1), 10))

        assertEquals(runTables().associateWith { 0 }, rows("finished"))
        assertEquals(unfinished, listOf("running", "waiting").map(::rows))
        assertEquals(0, store().deleteFinishedRuns(Instant.MAX, 10))
    }

    @Test
    fun `a turn with an unsettled write is never deleted, and goes like any other once it was reconciled and ended`(): Unit = runBlocking {
        val store = store()
        val paying = createAgent<Unit> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("pay", JsonObject(mapOf("order" to JsonPrimitive("order-7")))), FakeStep.reply("Paid."), FakeStep.reply("Settled."),
            )
            // An hour ago by its clock, so the write's own lease has ended by now.
            executionStore = store(clock = Clock.offset(Clock.systemUTC(), Duration.ofHours(-1)))
            tools {
                writeTool<PaidOrder>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { paid, _ -> "pay:${paid.order}" },
                ) { _, _, _ -> throw IOException("reset") }
            }
        }
        assertFailsWith<ExecutionConflictException> { paying.start("Pay", Unit, "unsettled", owner = null) }
        changedAt("unsettled", march)

        assertEquals(0, store.deleteFinishedRuns(Instant.MAX, 10))

        val open = store.loadRun("unsettled")!!.outcomeUnknown.single().step
        store.reconcileCompleted("unsettled", open, "paid order-7")
        assertIs<Turn.Completed>(paying.resume("unsettled", Unit, owner = null))
        changedAt("unsettled", march)
        assertEquals(1, store.deleteFinishedRuns(march.plusSeconds(1), 10))
        assertEquals(runTables().associateWith { 0 }, rows("unsettled"))
    }

    @Test
    fun `a run finished over a started step on request goes with that step`(): Unit = runBlocking {
        val store = store()
        val created = store.saveRun("given-up", RunStatus.Running, empty, RunSnapshot.NO_VERSION)
        store.startStep("given-up", book, empty, created)
        assertFailsWith<ExecutionConflictException> { store.finishRun("given-up") }
        store.finishRun("given-up", evenWithStartedSteps = true)
        changedAt("given-up", march)
        assertEquals(book, store.loadRun("given-up")!!.outcomeUnknown.single().step)

        assertEquals(1, store.deleteFinishedRuns(march.plusSeconds(1), 10))

        assertNull(store.loadRun("given-up"))
    }

    /** The intent of a call of `refund` that counts [amount] toward each of [keys]. */
    private fun counting(amount: Int, vararg keys: String): JsonObject = buildJsonObject {
        put("v", 1)
        put("tool", "refund")
        putJsonArray("limits") {
            keys.forEachIndexed { index, key ->
                addJsonObject {
                    put("name", "total:refund#${index + 1}")
                    put("key", key)
                    put("amount", amount)
                    put("max", 1_000)
                }
            }
        }
    }

    @Test
    fun `what a step left started held of a limit is used once its run is deleted, and not when the deletion fails`(): Unit = runBlocking {
        val store = store()
        for ((runId, keys) in mapOf("first" to arrayOf("b", "a"), "second" to arrayOf("a", "c"))) {
            val created = store.saveRun(runId, RunStatus.Running, empty, RunSnapshot.NO_VERSION)
            val refunded = store.completeStep(runId, book, empty, store.startStep(runId, book, counting(5, *keys), created))
            store.startStep(runId, StepKey("lost", 1), counting(60, *keys), refunded)
            store.finishRun(runId, evenWithStartedSteps = true)
            changedAt(runId, march)
        }
        val held = mapOf("a" to LimitTotal(10, 120), "b" to LimitTotal(5, 60), "c" to LimitTotal(5, 60))
        suspend fun totals() = held.keys.associateWith { store.limitTotal(it) }
        assertEquals(held, totals())
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql ->
            if (sql.startsWith("UPDATE ${tablePrefix}limit_totals") && watched.executed.any { it == sql }) throw SQLException("the disk is full", "53100")
        }

        assertFailsWith<SQLException> { store(watched.dataSource).deleteFinishedRuns(march.plusSeconds(1), 10) }
        assertEquals(held, totals())

        assertEquals(2, store.deleteFinishedRuns(march.plusSeconds(1), 10))
        assertEquals(mapOf("a" to LimitTotal(130, 0), "b" to LimitTotal(65, 0), "c" to LimitTotal(65, 0)), totals())
    }

    @Test
    fun `a total the application deleted counts what a step that held some of it did, and nothing for one that failed`(): Unit = runBlocking {
        val store = store()
        val created = store.saveRun("over", RunStatus.Running, empty, RunSnapshot.NO_VERSION)
        val first = store.startStep("over", book, counting(60, "a"), created)
        val both = store.startStep("over", StepKey("lost", 1), counting(30, "b"), first)
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate("DELETE FROM ${tablePrefix}limit_totals") } }

        val completed = store.completeStep("over", book, empty, both)
        store.failStep("over", StepKey("lost", 1), empty, completed)

        assertEquals(LimitTotal(60, 0), store.limitTotal("a"))
        assertEquals(LimitTotal(0, 0), store.limitTotal("b"))
    }

    @Test
    fun `the oldest change goes first and at most the limit goes in one call`(): Unit = runBlocking {
        for (age in listOf(3, 1, 5, 2, 4)) run("run-$age", at = march.minusSeconds(age * 86_400L))
        suspend fun left() = (1..5).filter { store().loadRun("run-$it") != null }

        assertEquals(2, store().deleteFinishedRuns(march, 2))
        assertEquals(listOf(1, 2, 3), left())
        assertEquals(2, store().deleteFinishedRuns(march, 2))
        assertEquals(listOf(1), left())
        assertEquals(1, store().deleteFinishedRuns(march, 2))
        assertEquals(0, store().deleteFinishedRuns(march, 2))
    }

    @Test
    fun `a run changed at or after the instant stays`(): Unit = runBlocking {
        run("at")
        run("after", at = march.plusSeconds(1))

        assertEquals(0, store().deleteFinishedRuns(Instant.MIN, 10))
        assertEquals(0, store().deleteFinishedRuns(march, 10))
        assertEquals(1, store().deleteFinishedRuns(march.plusSeconds(1), 10))

        assertNull(store().loadRun("at"))
        assertNotNull(store().loadRun("after"))
    }

    @Test
    fun `a finished run whose lease is held stays and does not hide the next one`(): Unit = runBlocking {
        val store = store()
        store.withRunLease("held") {
            store.saveRun("held", RunStatus.Finished, empty, RunSnapshot.NO_VERSION)
            changedAt("held", march.minusSeconds(60))
            run("free")

            assertEquals(1, store().deleteFinishedRuns(march.plusSeconds(1), 1))

            assertNotNull(store().loadRun("held"))
            assertNull(store().loadRun("free"))
        }
        assertEquals(1, store().deleteFinishedRuns(march.plusSeconds(1), 1))
        assertNull(store().loadRun("held"))
    }

    @Test
    fun `a deleted run id starts again as a new run with a record of its own`(): Unit = runBlocking {
        fullRun("again", RunStatus.Finished)
        store().deleteFinishedRuns(march.plusSeconds(1), 10)

        val store = store()
        val version = store.withRunLease("again") {
            val created = store.saveRun("again", RunStatus.Running, empty, RunSnapshot.NO_VERSION)
            store.startStep("again", book, empty, created)
        }

        assertEquals(2, version)
        val events = store.runRecord("again")["events"]!!.jsonArray
        assertEquals("0", (events.first() as JsonObject)["seq"].toString())
        assertEquals("\"run.created\"", (events.first() as JsonObject)["kind"].toString())
    }

    @Test
    fun `a call that fails part way deletes nothing`(): Unit = runBlocking {
        fullRun("first", RunStatus.Finished)
        fullRun("second", RunStatus.Finished)
        val before = listOf("first", "second").map(::rows)
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql ->
            if (sql.startsWith("DELETE FROM ${tablePrefix}run_leases") && watched.executed.any { it == sql }) {
                throw SQLException("the disk is full", "53100")
            }
        }

        assertFailsWith<SQLException> { store(watched.dataSource).deleteFinishedRuns(march.plusSeconds(1), 10) }

        assertEquals(before, listOf("first", "second").map(::rows))
    }

    @Test
    fun `two jobs at once count each run once`(): Unit = runBlocking {
        for (number in 1..12) run("run-$number")

        val counts = List(2) {
            async(Dispatchers.IO) {
                var deleted = 0
                do {
                    val now = store().deleteFinishedRuns(march.plusSeconds(1), 3)
                    deleted += now
                } while (now > 0)
                deleted
            }
        }.awaitAll()

        assertEquals(12, counts.sum())
        for (number in 1..12) assertNull(store().loadRun("run-$number"))
    }

    @Test
    fun `a limit that is not positive is refused`(): Unit = runBlocking {
        for (limit in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { store().deleteFinishedRuns(march, limit) }
        }
    }
}

class SqliteFinishedRunsTest : JdbcFinishedRunsTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-finished").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "finished.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresFinishedRunsTest : JdbcFinishedRunsTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_d") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL finished run deletion tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
