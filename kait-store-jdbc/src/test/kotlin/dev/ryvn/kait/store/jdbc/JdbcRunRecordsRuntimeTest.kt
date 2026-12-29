@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.records.RunRecordsRuntimeContract
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [RunRecordsRuntimeContract] on a JDBC store; a restart opens a new store over the same tables. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRunRecordsRuntimeContract : RunRecordsRuntimeContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private fun store(source: DataSource = newDataSource()) = JdbcExecutionStore(source, dialect, tablePrefix)

    override fun runtimeStore(): RunRecords {
        prepareStorage()
        return store().also { runBlocking { it.createSchema() } }
    }

    override fun reopenedStore(): RunRecords = store()

    override suspend fun fillRecord(runId: String, room: Int) = fillRunRecord(newDataSource(), tablePrefix, runId, room)

    /** Holds the lock of the record's head in the transaction that starts a step. */
    private fun heldAtHeadOfStart(): HeldStatement {
        var starting = false
        return HeldStatement(newDataSource()) { sql ->
            if (sql.startsWith("INSERT INTO ${tablePrefix}steps")) starting = true
            starting && "${tablePrefix}run_record_heads" in sql && (sql.startsWith("UPDATE") || sql.endsWith("FOR UPDATE"))
        }
    }

    private fun ending(record: JsonObject): Pair<String?, String?> = summary(record).let { text(it, "status") to text(it, "next") }

    @Test
    fun `cancelCuts - cancelled while a write's start waits for the head of the record, the write never runs`() = runBlocking {
        val reader = runtimeStore()
        val held = heldAtHeadOfStart().also { it.arm() }
        val model = FakeModel.ofSteps(book(), FakeStep.reply("Booked."))
        val turn = launch(Dispatchers.Default) {
            agent(store(held.dataSource), model, approve = false).start("Book", Unit, "cut-lock", owner = owner)
        }
        held.awaitReached()
        val before = events(reader.runRecord("cut-lock"))
        assertEquals("tool.moved", text(before.last(), "kind"), before.toString())

        turn.cancel()
        held.letGo()
        withTimeout(30.seconds) { turn.join() }

        assertTrue(turn.isCancelled)
        val record = reader.runRecord("cut-lock")
        assertEquals(before, events(record).take(before.size))
        assertEquals(listOf("run.cancelled", "lease.released"), kinds(record).takeLast(2))
        assertFalse("Authorized HandlerCalled Executing" in moves(record), moves(record).toString())
        assertEquals(1, summary(record)["uncertain"]!!.jsonArray.size)
        val open = assertFailsWith<ExecutionConflictException> { agent(reader, model).resume("cut-lock", Unit, owner) }
        assertEquals(ExecutionConflictReason.StepRunning, open.reason)
        assertEquals(0, bookings.get())
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `cancelCuts - cancelled while a scope's return is recorded, it keeps its record and nothing runs later`() = runBlocking {
        val store = runtimeStore()
        for (lost in listOf(false, true)) {
            val runId = "cut-close-$lost"
            val returning = CompletableDeferred<Unit>()
            val goOn = CompletableDeferred<Unit>()
            val closing = object : RunRecords by store {
                override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                    if (event["kind"]?.jsonPrimitive?.content == "run.returned") {
                        returning.complete(Unit)
                        goOn.await()
                        if (lost) throw IOException("the connection was lost")
                    }
                    store.appendRunEvent(runId, eventId, event)
                }
            }
            val ran = AtomicInteger()
            val model = FakeModel.ofSteps(FakeStep.reply("Planned."), FakeStep.reply("Planned again."))
            suspend fun plan(over: RunRecords, runId: String): String = agent(over, model).runScope(over, runId, Unit) {
                val step = durableStep<String>("plan", 1, boundTo = "plan") { "plan ${ran.incrementAndGet()}" }
                this.model.complete(ModelPortRequest(listOf(Message.User("Plan it."))))
                step
            }
            val scopes = launch(Dispatchers.Default) {
                plan(closing, runId)
                plan(closing, "$runId-next")
            }
            withTimeout(30.seconds) { returning.await() }
            val before = events(store.runRecord(runId))
            scopes.cancel()
            goOn.complete(Unit)
            withTimeout(30.seconds) { scopes.join() }

            assertTrue(scopes.isCancelled)
            val record = store.runRecord(runId)
            assertEquals(before, events(record).take(before.size))
            assertEquals(if (lost) emptyList() else listOf("run.returned"), kinds(record).drop(before.size))
            assertEquals(if (lost) "incomplete" to "resume" else "returned" to "done", ending(record))
            assertEquals(1, ran.get())
            assertEquals(1, model.requests.size)
            assertNull(store.loadRun("$runId-next"))
            assertEquals("plan 1", plan(store, runId))
            assertEquals(1, ran.get())
            assertEquals("returned" to "done", ending(store.runRecord(runId)))
        }
    }
}

class SqliteRunRecordsRuntimeTest : JdbcRunRecordsRuntimeContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-runtime-records").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "records.db").path}" }

    override fun prepareStorage() {
        directory.listFiles()?.forEach { it.delete() }
    }

    override fun disposeRuntime() {
        directory.deleteRecursively()
    }
}

class PostgresRunRecordsRuntimeTest : JdbcRunRecordsRuntimeContract() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_rt") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL runtime run record contract")
        disposeRuntime()
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeRuntime() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
