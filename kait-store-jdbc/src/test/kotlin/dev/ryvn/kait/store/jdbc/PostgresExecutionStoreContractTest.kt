@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The runs that hold one total at once. */
private const val HOT_RUNS = 6

/** The steps each of those runs starts and ends, an even number so that half of them fail. */
private const val HOT_STEPS = 10

/** The execution store contract on PostgreSQL with every session at [isolation]. */
abstract class PostgresExecutionStoreContract(private val isolation: String) : JdbcExecutionStoreContract() {

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_x") + "_"

    private val totals = tablePrefix + "limit_totals"

    /** How the statement begins that every try of a step's change runs once. */
    private val changeRun = "UPDATE ${tablePrefix}runs SET version"

    /** How the statements that hold an amount and that end what is held begin. */
    private val hold = "UPDATE $totals SET held = held +"
    private val settle = "UPDATE $totals SET used = used +"

    /** The intent of a call that counts 1 toward the total `tokens`. */
    private val counting =
        Json.parseToJsonElement("""{"v":1,"tool":"refund","limits":[{"name":"total:refund#1","key":"tokens","amount":1,"max":1000}]}""")

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL execution store contract at $isolation")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource(isolation)

    override fun disposeStore() {
        PostgresTestDatabase.dropTables(*Database.storeTables.map { tablePrefix + it }.toTypedArray())
    }

    @Test
    fun `every connection of this contract runs at the isolation level under test`() {
        assertEquals(isolation, PostgresTestDatabase.sessionIsolation(newDataSource()))
    }

    @Test
    fun `an amount added to a total another transaction is changing waits for it and is not tried again`(): Unit = runBlocking {
        val totals = tablePrefix + "limit_totals"
        val first = openSameStorage(Clock.systemUTC())
        assertEquals(LimitTotal(1, 0), first.addToLimitTotal("tokens", 1))
        val tries = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql.startsWith("INSERT INTO $totals")) tries.incrementAndGet() }
        val second = JdbcExecutionStore(watched.dataSource, dialect, tablePrefix, Clock.systemUTC())

        val added = newDataSource().connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.executeUpdate("UPDATE $totals SET used = used + 10 WHERE limit_key = 'tokens'") }
            val waiting = async(Dispatchers.IO) { second.addToLimitTotal("tokens", 5) }
            val start = TimeSource.Monotonic.markNow()
            while (waitingForARowOf(totals) == 0) {
                check(start.elapsedNow() < 30.seconds) { "No session waited for a row of $totals within 30 s." }
                delay(20)
            }
            other.commit()
            waiting.await()
        }

        assertEquals(LimitTotal(16, 0), added)
        assertEquals(1, tries.get(), "The transaction was run again, so the database aborted it at $isolation.")
    }

    @Test
    fun `steps of several runs that hold one limit key wait for each other, and no change is tried again`(): Unit = runBlocking {
        val setUp = openSameStorage(Clock.systemUTC())
        setUp.addToLimitTotal("tokens", 1)
        val versions = List(HOT_RUNS) { setUp.saveRun("run-$it", RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION) }
        val tries = AtomicInteger()
        val holds = AtomicInteger()

        val refused = whileTheTotalChanges(waiting = HOT_RUNS) {
            versions.mapIndexed { number, version ->
                async {
                    val watched = WatchedDataSource(newDataSource())
                    watched.before = { _, sql ->
                        if (sql.startsWith(changeRun)) tries.incrementAndGet()
                        if (sql.startsWith(hold)) holds.incrementAndGet()
                    }
                    runCatching { startAndEndSteps(storeOn(watched), "run-$number", version) }.exceptionOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        val steps = HOT_RUNS * HOT_STEPS
        assertEquals(
            Triple(emptyList(), 2 * steps, steps),
            Triple(refused.map { it.toString() }, tries.get(), holds.get()),
            "What reached the caller at $isolation, the tries of a start or an end, and the holds; more tries are changes the database aborted.",
        )
        assertEquals(LimitTotal(used = 11L + steps / 2, held = 0), setUp.limitTotal("tokens"))
    }

    /** Starts [HOT_STEPS] steps of [runId], one after the other, that each hold 1 of the total `tokens`; every second one fails. */
    private suspend fun startAndEndSteps(store: ExecutionStore, runId: String, created: Long) {
        var version = created
        for (number in 1..HOT_STEPS) {
            val step = StepKey("refund-$number", 1)
            version = store.startStep(runId, step, counting, version)
            version = if (number % 2 == 0) store.failStep(runId, step, JsonPrimitive("no"), version) else store.completeStep(runId, step, JsonPrimitive("ok"), version)
        }
    }

    @Test
    fun `a deletion of finished runs that ends what they held waits for a total another transaction is changing and is not tried again`(): Unit = runBlocking {
        val setUp = openSameStorage(Clock.systemUTC())
        for (runId in listOf("lost-1", "lost-2")) {
            val created = setUp.saveRun(runId, RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION)
            setUp.saveRun(runId, RunStatus.Finished, JsonPrimitive("s"), setUp.startStep(runId, StepKey("refund", 1), counting, created))
        }
        val deletions = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql.startsWith("DELETE FROM ${tablePrefix}runs ")) deletions.incrementAndGet() }

        val deleted = whileTheTotalChanges(waiting = 1) {
            storeOn(watched).deleteFinishedRuns(Instant.MAX, 10)
        }

        assertEquals(2, deleted)
        assertEquals(2, deletions.get(), "The transaction was run again, so the database aborted it at $isolation.")
        assertEquals(LimitTotal(used = 12, held = 0), setUp.limitTotal("tokens"))
    }

    @Test
    fun `a total deleted while a step's change is under way is made again, so the change counts and is not refused`(): Unit = runBlocking {
        val setUp = openSameStorage(Clock.systemUTC())
        setUp.addToLimitTotal("tokens", 1)
        val created = setUp.saveRun("run-1", RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION)
        val watched = WatchedDataSource(newDataSource())
        val deletions = AtomicInteger()
        fun deleteBefore(statement: String) {
            val once = AtomicBoolean(true)
            watched.before = { _, sql ->
                if (sql.startsWith(statement) && once.getAndSet(false)) {
                    PostgresTestDatabase.execute("DELETE FROM $totals WHERE limit_key = 'tokens'")
                    deletions.incrementAndGet()
                }
            }
        }

        deleteBefore(hold)
        val started = storeOn(watched).startStep("run-1", StepKey("refund", 1), counting, created)
        assertEquals(LimitTotal(used = 0, held = 1), setUp.limitTotal("tokens"))

        deleteBefore(settle)
        storeOn(watched).completeStep("run-1", StepKey("refund", 1), JsonPrimitive("ok"), started)
        assertEquals(LimitTotal(used = 1, held = 0), setUp.limitTotal("tokens"))
        assertEquals(2, deletions.get())
    }

    @Test
    fun `a step of a run that another worker creates under a lease meanwhile is refused outside that lease`(): Unit = runBlocking {
        val owner = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)
        val watched = WatchedDataSource(newDataSource())
        val once = AtomicBoolean(true)
        watched.before = { _, sql ->
            if (sql.startsWith(changeRun) && once.getAndSet(false)) {
                runBlocking { owner.withRunLease("run-1") { owner.saveRun("run-1", RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION) } }
            }
        }

        // Version 1 is what a worker still holds of a run that was deleted and whose id is used again.
        val refused = assertFailsWith<ExecutionConflictException> {
            withContext(Dispatchers.IO) { storeOn(watched).startStep("run-1", StepKey("refund", 1), counting, 1) }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, refused.reason)
        assertEquals(emptyList(), owner.loadRun("run-1")!!.steps)
        assertEquals(LimitTotal(0, 0), owner.limitTotal("tokens"))
    }

    @Test
    fun `a change the database aborts on every try says that nobody changed the run, unless somebody did`(): Unit = runBlocking {
        val setUp = openSameStorage(Clock.systemUTC())
        val created = setUp.saveRun("run-1", RunStatus.Running, JsonPrimitive("s"), RunSnapshot.NO_VERSION)
        val tries = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql.startsWith(hold)) throw SQLException("aborted for try ${tries.incrementAndGet()}", "40001") }
        suspend fun refusal() = assertFailsWith<ExecutionConflictException> { storeOn(watched).startStep("run-1", StepKey("refund", 1), counting, created) }

        val busy = refusal()

        assertEquals(CONTENTION_ATTEMPTS, tries.get())
        assertEquals(listOf<Any?>("KAIT-E126", ExecutionConflictReason.StaleVersion, created, created), listOf(busy.code, busy.reason, busy.expectedVersion, busy.actualVersion))
        assertTrue("other transactions kept changing a row it needs" in busy.message!! && "Make the same change again" in busy.message!!, busy.message)
        assertEquals(emptyList(), setUp.loadRun("run-1")!!.steps)

        // The connection of the last try is closed before the store reads the version it reports.
        watched.after = { _, sql ->
            if (sql == WatchedDataSource.CLOSE && tries.compareAndSet(2 * CONTENTION_ATTEMPTS, 0)) {
                runBlocking { setUp.saveRun("run-1", RunStatus.Running, JsonPrimitive("moved on"), created) }
            }
        }
        val stale = refusal()
        assertEquals<Pair<Long?, Long?>>(created to created + 1, stale.expectedVersion to stale.actualVersion)
        assertTrue("another writer changed it first" in stale.message!! && "kept changing a row" !in stale.message!!, stale.message)
    }

    @Test
    fun `an amount added to a total leaves a connection that is used again at the level it had`(): Unit = runBlocking {
        openSameStorage(Clock.systemUTC()).addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val store = JdbcExecutionStore(OneConnection(newDataSource(), kept), dialect, tablePrefix, Clock.systemUTC())
            val level = kept.transactionIsolation

            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))

            assertEquals(level, kept.transactionIsolation)
            assertEquals(isolation, shownLevel(kept))
        }
    }

    @Test
    fun `a transaction that fails leaves a connection that is used again at the level and commit mode it had`(): Unit = runBlocking {
        openSameStorage(Clock.systemUTC()).addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val failing = AtomicBoolean(false)
            // The database itself refuses a statement, so the transaction is one that only a rollback ends.
            val source = OneConnection(
                newDataSource(),
                kept,
                beforeStatement = { if (failing.get()) kept.createStatement().use { it.execute("SELECT 1/0") } },
            )
            val store = JdbcExecutionStore(source, dialect, tablePrefix, Clock.systemUTC())
            assertEquals(LimitTotal(1, 0), store.limitTotal("tokens"))
            val level = kept.transactionIsolation
            failing.set(true)

            // At every level a session can have one of the two moves it: the read raises it, the addition lowers it.
            assertFailsWith<SQLException> { store.limitTotal("tokens") }
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit, "after a read that failed")
            assertEquals(isolation, shownLevel(kept))
            assertFailsWith<SQLException> { store.addToLimitTotal("tokens", 5) }
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit, "after an addition that failed")
            assertEquals(isolation, shownLevel(kept))

            failing.set(false)
            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))
            assertEquals(level to true, kept.transactionIsolation to kept.autoCommit)
        }
    }

    @Test
    fun `a rollback that fails leaves the transaction open, so that half a change is not stored`(): Unit = runBlocking {
        val other = openSameStorage(Clock.systemUTC())
        other.addToLimitTotal("tokens", 1)
        newDataSource().connection.use { kept ->
            val failing = AtomicBoolean(false)
            // The addition has changed the row when its last statement, the read of the total, fails.
            val source = OneConnection(
                newDataSource(),
                kept,
                beforeStatement = { sql -> if (failing.get() && sql.startsWith("SELECT")) throw SQLException("the statement failed") },
                beforeRollback = { if (failing.get()) throw SQLException("the rollback failed") },
            )
            val store = JdbcExecutionStore(source, dialect, tablePrefix, Clock.systemUTC())
            assertEquals(LimitTotal(1, 0), store.limitTotal("tokens"))
            val level = kept.transactionIsolation
            failing.set(true)

            val failure = assertFailsWith<SQLException> { store.addToLimitTotal("tokens", 5) }

            assertEquals("the statement failed", failure.message)
            assertEquals(listOf("the rollback failed"), failure.suppressed.map { it.message })
            assertFalse(kept.autoCommit, "Auto-commit was turned on while the transaction was open, which commits it.")
            assertEquals(LimitTotal(1, 0), other.limitTotal("tokens"))

            // What the owner of the connection does next, a pool when the connection is closed: roll back and reset.
            failing.set(false)
            kept.rollback()
            kept.autoCommit = true
            kept.transactionIsolation = level
            assertEquals(LimitTotal(1, 0), other.limitTotal("tokens"))
            assertEquals(LimitTotal(6, 0), store.addToLimitTotal("tokens", 5))
            assertEquals(isolation, shownLevel(kept))
        }
    }

    /**
     * A data source that hands out [kept] every time and never closes it, as a pool hands a connection out again.
     * [beforeStatement] is called with the text of each statement before it is prepared, and [beforeRollback] before
     * each rollback; what either throws is what the store sees.
     */
    private class OneConnection(
        source: DataSource,
        kept: Connection,
        beforeStatement: (String) -> Unit = {},
        beforeRollback: () -> Unit = {},
    ) : DataSource by source {
        private val unclosed = object : Connection by kept {
            override fun close() = Unit

            override fun prepareStatement(sql: String): PreparedStatement {
                beforeStatement(sql)
                return kept.prepareStatement(sql)
            }

            override fun rollback() {
                beforeRollback()
                kept.rollback()
            }
        }

        override fun getConnection(): Connection = unclosed

        override fun getConnection(username: String?, password: String?): Connection = unclosed
    }

    private fun storeOn(watched: WatchedDataSource) = JdbcExecutionStore(watched.dataSource, dialect, tablePrefix, Clock.systemUTC())

    /**
     * What [work] returns, which starts while another transaction has changed the total `tokens`; that one adds 10 to `used`
     * and commits once [waiting] sessions wait for it.
     */
    private suspend fun <T> whileTheTotalChanges(waiting: Int, work: suspend CoroutineScope.() -> T): T = coroutineScope {
        newDataSource().connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.executeUpdate("UPDATE $totals SET used = used + 10 WHERE limit_key = 'tokens'") }
            val working = async(Dispatchers.IO, block = work)
            val start = TimeSource.Monotonic.markNow()
            while (waitingForARowOf(totals) < waiting) {
                check(start.elapsedNow() < 30.seconds) { "Fewer than $waiting sessions waited for a row of $totals within 30 s." }
                delay(20)
            }
            other.commit()
            working.await()
        }
    }

    private fun shownLevel(connection: Connection): String =
        connection.createStatement().use { statement ->
            statement.executeQuery("SHOW transaction_isolation").use { row ->
                row.next()
                row.getString(1)
            }
        }

    private fun waitingForARowOf(table: String): Int =
        PostgresTestDatabase.dataSource().connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND position(? in query) > 0",
            ).use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { row ->
                    row.next()
                    row.getInt(1)
                }
            }
        }
}

class PostgresExecutionStoreContractTest : PostgresExecutionStoreContract("read committed")

class PostgresRepeatableReadExecutionStoreContractTest : PostgresExecutionStoreContract("repeatable read")

class PostgresSerializableExecutionStoreContractTest : PostgresExecutionStoreContract("serializable")
