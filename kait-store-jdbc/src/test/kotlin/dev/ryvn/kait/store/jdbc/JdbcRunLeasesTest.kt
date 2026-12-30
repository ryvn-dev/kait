@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.runScope
import dev.ryvn.kait.leases.RunLeasesContract
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** [RunLeasesContract] on a JDBC store, plus what only the SQL tables show: migration, the database clock and locks. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRunLeasesContract : RunLeasesContract() {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    private var timing = LeaseTiming()

    private fun store(source: DataSource = newDataSource(), clock: Clock? = null) =
        JdbcExecutionStore(source, dialect, tablePrefix, clock).also { it.leaseTiming = timing }

    override fun leasedStore(
        ttlMillis: Long,
        renewMillis: Long,
        watchdogMillis: Long,
        workerTime: TimeSource.WithComparableMarks,
    ): RunLeases {
        prepareStorage()
        timing = LeaseTiming(ttlMillis, renewMillis.milliseconds, watchdogMillis.milliseconds, timeSource = workerTime)
        return store().also { runBlocking { it.createSchema() } }
    }

    override fun secondStore(): RunLeases = store()

    override fun leaseEpoch(runId: String): Long? =
        query("SELECT epoch FROM ${tablePrefix}run_leases WHERE run_id = '$runId'").singleOrNull()?.toLong()

    override fun leaseNonce(runId: String): String? =
        query("SELECT nonce FROM ${tablePrefix}run_leases WHERE run_id = '$runId'").singleOrNull()

    override fun leaseEnd(runId: String): Long =
        query("SELECT until_ms FROM ${tablePrefix}run_leases WHERE run_id = '$runId'").single()!!.toLong()

    override fun expireLease(runId: String) = execute("UPDATE ${tablePrefix}run_leases SET until_ms = 0 WHERE run_id = '$runId'")

    @Test
    fun `a lease reads the database's time even when the store has a clock`() = runBlocking {
        val leased = leasedStore(60_000, 10_000, 59_000)
        val skewed = store(clock = Clock.fixed(Instant.parse("2001-01-01T00:00:00Z"), ZoneOffset.UTC))
        skewed.withRunLease("clock") { skewed.saveRun("clock", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION) }
        val until = query("SELECT until_ms FROM ${tablePrefix}run_leases WHERE run_id = 'clock'").single()!!.toLong()
        assertTrue(until > Instant.now().toEpochMilli() + 50_000, "until_ms $until is not 60 s past the database's time")
        leased.checkRunLease("never-saved")
    }

    @Test
    fun `a change that waited past the lease end on the database's time rolls back`() = runBlocking {
        leasedStore(ttlMillis = 400, renewMillis = 60_000, watchdogMillis = 60_000)
        val inside = CountDownLatch(1)
        val wait = CountDownLatch(1)
        val watched = WatchedDataSource(newDataSource()).apply {
            before = { _, sql ->
                if (sql.startsWith("UPDATE ${tablePrefix}runs SET version = ?, updated_at")) {
                    inside.countDown()
                    wait.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val slow = store(watched.dataSource)
        val result = slow.withRunLease("wait") {
            coroutineScope {
                val v = slow.saveRun("wait", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
                val change = async(Dispatchers.IO) { runCatching { slow.startStep("wait", StepKey("s", 1), JsonPrimitive("s"), v) } }
                if (!inside.await(5, TimeUnit.SECONDS)) throw AssertionError("startStep never reached the run update", change.await().exceptionOrNull())
                delay(600)
                wait.countDown()
                change.await().exceptionOrNull() to v
            }
        }
        val (failure, before) = result
        assertTrue(failure is ExecutionConflictException && failure.reason == ExecutionConflictReason.StaleVersion, "got $failure")
        val stored = slow.loadRun("wait")!!
        assertEquals(before, stored.run.version)
        assertEquals(emptyList<StepRecord>(), stored.steps)
    }

    @Test
    fun `a random source slower than the lease delays its start, and holds no lock and takes no time of the lease`() = runBlocking {
        leasedStore(ttlMillis = 2_000, renewMillis = 500, watchdogMillis = 1_900)
        val time = TestTimeSource()
        val other = store()
        val slow = store()
        slow.leaseTiming = LeaseTiming(2_000, 500.milliseconds, 1_900.milliseconds, timeSource = time) {
            runBlocking { other.withRunLease("seeded") { } }
            time += 8.seconds
            UUID.randomUUID().toString()
        }
        slow.withRunLease("seeded") {
            slow.saveRun("seeded", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        }
        assertEquals(RunStatus.Running, slow.loadRun("seeded")?.run?.status)
        assertEquals(2, leaseEpoch("seeded"))
    }

    @Test
    fun `a caller cancelled as its lease commits leaves the run free for the next worker`() = runBlocking {
        leasedStore(60_000, 10_000, 59_000)
        val committed = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val watched = WatchedDataSource(newDataSource()).apply {
            after = { _, sql ->
                if (sql == WatchedDataSource.COMMIT) {
                    committed.countDown()
                    cancelled.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val ran = AtomicBoolean()
        val caller = launch(Dispatchers.Default) { store(watched.dataSource).withRunLease("cut") { ran.set(true) } }
        assertTrue(committed.await(5, TimeUnit.SECONDS), "the lease never committed")
        assertEquals(1L, leaseEpoch("cut"))
        caller.cancel()
        cancelled.countDown()
        caller.join()
        assertFalse(ran.get())
        val next = runCatching { store().withRunLease("cut") { } }
        assertNull(next.exceptionOrNull(), "nobody works on the run, and the next worker is refused")
    }

    @Test
    fun `a leased run deleted with SQL is never leased or created again`() = runBlocking {
        val store = leasedStore(60_000, 10_000, 59_000)
        store.withRunLease("gone") { store.saveRun("gone", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION) }
        execute("DELETE FROM ${tablePrefix}runs WHERE run_id = 'gone'")
        val lease = assertFailsWith<ExecutionConflictException> { store.withRunLease("gone") { } }
        assertEquals(ExecutionConflictReason.RunNotFound, lease.reason)
        val created = assertFailsWith<ExecutionConflictException> {
            store.saveRun("gone", RunStatus.Running, JsonPrimitive("again"), RunSnapshot.NO_VERSION)
        }
        assertEquals(ExecutionConflictReason.StaleVersion, created.reason)
        assertEquals(emptyList<String?>(), query("SELECT run_id FROM ${tablePrefix}runs WHERE run_id = 'gone'"))
    }

    @Test
    fun `migrateSchema keeps version 4 runs as they were and an enrolled run never enters a step started before`() = runBlocking {
        val current = leasedStore(60_000, 10_000, 59_000) as JdbcExecutionStore
        var v = current.saveRun("old", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        v = current.startStep("old", StepKey("done", 1), JsonPrimitive("intent"), v)
        v = current.completeStep("old", StepKey("done", 1), JsonPrimitive("result"), v)
        v = current.startStep("old", StepKey("open", 1), JsonPrimitive("intent"), v)
        current.saveRun("enrolled", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION).let { e ->
            current.startStep("enrolled", StepKey("charge", 1), JsonPrimitive("intent"), e)
        }
        val before = current.loadRun("old")!!
        takenBack(tablePrefix, 4).forEach(::execute)
        val refused = assertFailsWith<KaitConfigurationException> { store().createSchema() }
        assertTrue(refused.message!!.contains("records schema version 4") && refused.message!!.contains("migrateSchema"), refused.message)

        store().migrateSchema()
        store().migrateSchema()
        val migrated = store().also { it.createSchema() }
        assertEquals(listOf("7"), query("SELECT version FROM ${tablePrefix}schema WHERE name = 'execution'"))
        val after = migrated.loadRun("old")!!
        assertEquals(before.run.version, after.run.version)
        assertEquals(before.steps.map { it::class to it.runVersion }, after.steps.map { it::class to it.runVersion })
        migrated.saveRun("old", RunStatus.Running, JsonPrimitive("moved on"), v)
        assertEquals(
            ExecutionConflictReason.StaleVersion,
            assertFailsWith<ExecutionConflictException> { migrated.withRunLease("old") { } }.reason,
        )

        execute("UPDATE ${tablePrefix}run_leases SET mode = 'leased', epoch = 0 WHERE run_id = 'enrolled'")
        migrated.withRunLease("enrolled") {
            val stored = migrated.loadRun("enrolled")!!
            val unknown = assertFailsWith<ExecutionConflictException> {
                migrated.startStep("enrolled", StepKey("charge", 1), JsonPrimitive("intent"), stored.run.version)
            }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        }
        assertEquals(1L, leaseEpoch("enrolled"))
    }

    @Test
    fun `migrateSchema leaves what a run of version 3 or 4 reads as identical`() = runBlocking {
        val current = leasedStore(60_000, 10_000, 59_000)
        var v = current.saveRun("trip", RunStatus.Running, JsonPrimitive("searching"), RunSnapshot.NO_VERSION)
        for ((step, end) in listOf("search" to "hotel-1", "charge" to "declined", "book" to null)) {
            v = current.startStep("trip", StepKey(step, 1), JsonPrimitive("$step intent"), v)
            when (step) {
                "search" -> v = current.completeStep("trip", StepKey(step, 1), JsonPrimitive(end), v)
                "charge" -> v = current.failStep("trip", StepKey(step, 1), JsonPrimitive(end), v)
            }
        }
        for (approval in listOf("approved", "denied", "undecided")) {
            val binding = ApprovalBinding("trip", StepKey("pay-$approval", 1), "pay", "sha256:00", "alice", "acme", "v1")
            v = current.requestApproval("trip", approval, binding, Instant.now().plusSeconds(3_600), v)
        }
        current.decideApproval("trip", "approved", true, "bob")
        current.decideApproval("trip", "denied", false, "bob")
        current.saveRun("trip", RunStatus.Waiting, JsonPrimitive("waits"), v)
        val before = current.loadRun("trip")!!
        assertEquals(listOf(StepRecord.Completed::class, StepRecord.Failed::class, StepRecord.Started::class), before.steps.map { it::class })
        assertEquals(listOf(ApprovalState.Approved, ApprovalState.Denied, ApprovalState.Pending), before.approvals.map { it.state })

        for (version in listOf(4, 3)) {
            takenBack(tablePrefix, version).forEach(::execute)
            assertEquals(listOf("$version"), query("SELECT version FROM ${tablePrefix}schema WHERE name = 'execution'"))
            store().migrateSchema()
            assertEquals(before, store().loadRun("trip"), "from version $version")
        }
    }

    @Test
    fun `migrateSchema refuses a run lease table it did not write and changes nothing`() = runBlocking {
        leasedStore(60_000, 10_000, 59_000)
        takenBack(tablePrefix, 4).filterNot { "run_leases" in it }.forEach(::execute)
        val refused = assertFailsWith<KaitConfigurationException> { store().migrateSchema() }
        assertEquals("KAIT-E217", refused.code)
        assertTrue(refused.message!!.contains("${tablePrefix}run_leases already exists"), refused.message)
        assertEquals(listOf("execution 4", "files 1"), query("SELECT name || ' ' || version FROM ${tablePrefix}schema ORDER BY name"))
    }

    /**
     * Runs [work] on a store whose statement that starts with [sql] waits once [HeldStatement.arm] was called, cancels it there,
     * calls [afterCut] and lets the statement go on, to fail with [failure] when there is one.
     */
    private suspend fun cutWhileWaiting(
        sql: String,
        failure: SQLException? = null,
        afterCut: () -> Unit = {},
        work: suspend (store: JdbcExecutionStore, held: HeldStatement) -> Unit,
    ): HeldStatement = coroutineScope {
        val held = HeldStatement(newDataSource(), failure) { it.startsWith(sql) }
        val job = launch(Dispatchers.Default) { work(store(held.dataSource), held) }
        held.awaitReached()
        job.cancel()
        afterCut()
        held.letGo()
        withTimeout(30.seconds) { job.join() }
        assertTrue(job.isCancelled)
        held
    }

    @Test
    fun `a scope cancelled while the start of its step waits in the database never enters the step, nor does a later one`() = runBlocking {
        leasedStore(60_000, 10_000, 59_000)
        val entered = CopyOnWriteArrayList<String>()

        cutWhileWaiting("INSERT INTO ${tablePrefix}steps") { store, held ->
            store.runScope("cut-start") {
                durableStep<String>("first", 1, boundTo = "first") { entered += "first"; "one" }
                held.arm()
                durableStep<String>("second", 1, boundTo = "second") { entered += "second"; "two" }
                durableStep<String>("third", 1, boundTo = "third") { entered += "third"; "three" }
            }
        }

        assertEquals(listOf("first"), entered)
        val stored = store().loadRun("cut-start")!!
        assertEquals(listOf(StepKey("first", 1), StepKey("second", 1)), stored.steps.map { it.step })
        assertIs<StepRecord.Completed>(stored.steps[0])
        assertIs<StepRecord.Started>(stored.steps[1])
        assertEquals(stored.steps[1].runVersion, stored.run.version)
        assertNull(leaseNonce("cut-start"))
        val unknown = assertFailsWith<ExecutionConflictException> {
            store().runScope("cut-start") { durableStep<String>("second", 1, boundTo = "second") { entered += "second"; "two" } }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(listOf("first"), entered)
        assertEquals(stored.run.version, store().loadRun("cut-start")!!.run.version)
    }

    @Test
    fun `a scope cancelled while a renewal waits in the database starts no step after it and gives the lease up`() = runBlocking {
        leasedStore(60_000, 100, 59_000)
        val entered = CopyOnWriteArrayList<String>()
        val goOn = CompletableDeferred<Unit>()

        val held = cutWhileWaiting("UPDATE ${tablePrefix}run_leases SET until_ms", afterCut = { goOn.complete(Unit) }) { store, held ->
            store.runScope("cut-renewal") {
                durableStep<String>("first", 1, boundTo = "first") { entered += "first"; "one" }
                held.arm()
                goOn.await()
                durableStep<String>("second", 1, boundTo = "second") { entered += "second"; "two" }
            }
        }

        assertEquals(1, held.count, "the lease was renewed after the cut")
        assertEquals(listOf("first"), entered)
        val stored = store().loadRun("cut-renewal")!!
        assertEquals(StepKey("first", 1), assertIs<StepRecord.Completed>(stored.steps.single()).step)
        assertEquals(stored.steps.single().runVersion, stored.run.version)
        assertNull(leaseNonce("cut-renewal"))
    }

    @Test
    fun `a caller cancelled while the release of its lease waits in the database gives the lease up and starts nothing more`() = runBlocking {
        leasedStore(60_000, 10_000, 59_000)
        val entered = CopyOnWriteArrayList<String>()
        suspend fun first(store: JdbcExecutionStore, after: () -> Unit = {}): String = store.runScope("cut-release") {
            durableStep<String>("first", 1, boundTo = "first") { entered += "first"; "one" }.also { after() }
        }

        val busy = SQLException("the database is locked", "40001", 5)
        val held = cutWhileWaiting("UPDATE ${tablePrefix}run_leases SET nonce = NULL", failure = busy) { store, held ->
            first(store, after = held::arm)
            store.runScope("next") { durableStep<String>("second", 1, boundTo = "second") { entered += "second"; "two" } }
        }

        assertEquals(2, held.count, "the release that found the database locked was not tried again")
        assertEquals(listOf("first"), entered)
        assertNull(store().loadRun("next"))
        assertNull(leaseEpoch("next"))
        assertNull(leaseNonce("cut-release"))
        val stored = store().loadRun("cut-release")!!
        assertEquals(assertIs<StepRecord.Completed>(stored.steps.single()).runVersion, stored.run.version)
        assertEquals("one", first(store()))
        assertEquals(listOf("first"), entered)
        assertEquals(2L, leaseEpoch("cut-release"))
    }

    /** A store whose first renewal the database ends at its time limit, which completes [failed]. */
    private fun storeWithOneFailedRenewal(failed: CompletableDeferred<Unit>): JdbcExecutionStore {
        leasedStore(ttlMillis = 60_000, renewMillis = 100, watchdogMillis = 59_000)
        val watched = WatchedDataSource(newDataSource()).apply {
            before = { _, sql ->
                if (sql.startsWith("UPDATE ${tablePrefix}run_leases SET until_ms") && failed.complete(Unit)) {
                    throw SQLException("canceling statement due to statement timeout", "57014")
                }
            }
        }
        return store(watched.dataSource)
    }

    @Test
    fun `a renewal refused after an earlier one failed is what the caller gets, with the failure under it`() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val store = storeWithOneFailedRenewal(failed)
        val lost = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("refused") {
                failed.await()
                expireLease("refused")
                withTimeout(30.seconds) { awaitCancellation() }
            }
        }
        val refused = assertIs<ExecutionConflictException>(lost.suppressed.single())
        assertIs<SQLException>(refused.suppressed.single())
        Unit
    }

    @Test
    fun `a renewal that failed before one succeeded is no lost lease when the block ends on its own time limit`() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val store = storeWithOneFailedRenewal(failed)
        var recovered = false
        val ended = runCatching {
            store.withRunLease("renewed") {
                failed.await()
                awaitRenewals("renewed")
                recovered = true
                withTimeout(1.milliseconds) { awaitCancellation() }
            }
        }.exceptionOrNull()
        // The wait for the renewals has a time limit too, and ends with the same type.
        assertTrue(recovered, "no renewal succeeded after the failed one: $ended")
        assertIs<TimeoutCancellationException>(ended)
        Unit
    }

    protected fun execute(sql: String) {
        newDataSource().connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    protected fun query(sql: String): List<String?> =
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { row -> buildList { while (row.next()) add(row.getString(1)) } }
            }
        }
}

class SqliteRunLeasesTest : JdbcRunLeasesContract() {
    private val directory: File = Files.createTempDirectory("kait-sqlite-leases").toFile()

    override val dialect: JdbcDialect = JdbcDialect.Sqlite

    override val tablePrefix: String = "kait_"

    // The contract reads the tables while the store writes them, and a read is not tried again as the store's are.
    override fun newDataSource(): DataSource =
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "leases.db").path}"; setBusyTimeout(60_000) }

    override fun dispose() {
        directory.deleteRecursively()
    }
}

class PostgresRunLeasesTest : JdbcRunLeasesContract() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_l") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL run lease contract")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun dispose() {
        PostgresTestDatabase.dropTables(*Database.storeTables.map { tablePrefix + it }.toTypedArray())
    }
}
