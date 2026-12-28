@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reconciler (process B) that records a result for a Started step while its owner (process A) is still inside the
 * block: the outcome docs/durable-steps.md "Reconciling a started step" states. Two data sources over one database
 * stand for the two processes.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcLiveOwnerReconcileTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    /** A hotel that deduplicates by idempotency key: a repeated key returns the first booking. */
    private class Hotel {
        private val bookings = ConcurrentHashMap<String, String>()
        private val made = AtomicInteger()

        fun book(key: String): String = bookings.computeIfAbsent(key) { "confirmation-${made.incrementAndGet()}" }

        fun find(key: String): String? = bookings[key]

        val count: Int get() = bookings.size
    }

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    @Test
    fun `a reconciler that fails a step its live owner is running wins the record, and the key deduplicates the retry`(): Unit = runBlocking {
        val processA = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)
        val processB = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)
        val runId = "run-live-owner"
        val step = StepKey("book-room", 1)
        val bookingKey = "booking-42"
        val longestStep = Duration.ofMinutes(10)
        val hotel = Hotel()
        val inBlock = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val agent = createAgent { model = FakeModel.scripted("unused") }

        val owner = async(Dispatchers.Default) {
            runCatching {
                agent.runScope(processA, runId) {
                    durableStep<String>("book-room", 1, boundTo = bookingKey) {
                        inBlock.complete(Unit)
                        proceed.await()
                        hotel.book(bookingKey)
                    }
                }
            }
        }
        withTimeout(30_000) { inBlock.await() }

        assertTrue(processB.listResumableRuns(10).any { it.runId == runId })
        val stored = processB.loadRun(runId)!!
        val started = stored.outcomeUnknown.single()
        assertEquals(step, started.step)
        val startedAt = assertNotNull(started.startedAt)
        assertTrue(Duration.between(startedAt, Instant.now()) < longestStep, "the age rule says the owner may be alive")
        assertNull(hotel.find(bookingKey))

        processB.failStep(
            runId, step,
            buildJsonObject {
                put("v", 1)
                put("type", "NotBooked")
                put("message", "the hotel has no booking for this key")
            },
            stored.run.version,
        )
        proceed.complete(Unit)
        val ownerFailure = owner.await().exceptionOrNull()

        assertIs<ExecutionConflictException>(ownerFailure)
        assertEquals("KAIT-E126", ownerFailure.code)
        assertEquals(ExecutionConflictReason.StaleVersion, ownerFailure.reason)
        assertEquals(RunOutcome.CheckpointFailure, ownerFailure.outcome)
        assertEquals("confirmation-1", hotel.find(bookingKey))
        val failed = assertIs<StepRecord.Failed>(processB.loadRun(runId)!!.stepRecord(step))
        assertEquals("NotBooked", failed.error.jsonObject.getValue("type").jsonPrimitive.content)

        val retried = agent.runScope(processB, runId) {
            durableStep<String>("book-room", 2, boundTo = bookingKey) { hotel.book(bookingKey) }
        }

        assertEquals("confirmation-1", retried)
        assertEquals(1, hotel.count)
    }
}

class SqliteLiveOwnerReconcileTest : JdbcLiveOwnerReconcileTest() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-live-owner").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }

    override fun disposeStorage() {
        directory.deleteRecursively()
    }
}

class PostgresLiveOwnerReconcileTest : JdbcLiveOwnerReconcileTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_l") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL live-owner reconciliation test")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(*Database.storeTables.map { tablePrefix + it }.toTypedArray())
    }
}
