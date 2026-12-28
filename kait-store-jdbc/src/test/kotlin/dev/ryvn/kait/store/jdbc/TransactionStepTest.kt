@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.plainText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A change of the application and the record of its step are one commit, whoever opens and ends the transaction. */
@Tag(ALSO_WITH_CODEC)
abstract class TransactionStepTest : TransactionStepFixture() {

    @Serializable
    private data class Receipt(val number: String, val cents: Int)

    /** What a transaction that the database aborted for another one throws. */
    private val aborted: SQLException
        get() = if (database.dialect == JdbcDialect.Sqlite) SQLException("busy", null, 5) else SQLException("serialize", "40001")

    private val broken: SQLException get() = SQLException("the connection broke", "08006")

    @TestFactory
    fun theChangeAndItsRecordAreOneCommit(): List<DynamicTest> = eachForm { form ->
        val beside = mutableListOf<Pair<Int, Boolean>>()
        val outcome = form.step("r1") { connection ->
            debit(connection, "r1").also { beside += changes("r1") to (runBlocking { store().loadRun("r1") } != null) }
        }
        assertEquals(1L, assertDone(outcome, repeated = false))
        assertEquals(listOf(0 to false), beside, "another connection saw a part of it")
        val stored = store().loadRun("r1")!!
        assertEquals(RunStatus.Finished, stored.run.status)
        assertIs<StepRecord.Completed>(stored.steps.single())
        assertEquals(1L, assertDone(form.step("r1") { error("made again") }, repeated = true))
        assertEquals(1, changes("r1"))
    }

    @TestFactory
    fun aBlockThatThrowsLeavesNeither(): List<DynamicTest> = eachForm { form ->
        val thrown = assertFailsWith<IllegalStateException> { form.step("r1") { debit(it, "r1"); error("no money") } }
        assertEquals("no money", thrown.message)
        assertEquals(0, changes("r1"))
        assertNull(store().loadRun("r1"))
        assertEquals(1L, assertDone(form.step("r1"), repeated = false))
        assertEquals(1, changes("r1"))
    }

    @TestFactory
    fun whatTheApplicationsStatementSaidIsThrownAsItIs(): List<DynamicTest> = eachForm { form ->
        val said = assertFailsWith<SQLException> { form.step("r1") { connection -> connection.createStatement().use { it.execute("DELETE FROM not_there") }; 1L } }
        assertContains(said.message.orEmpty(), "not_there")
        assertNull(store().loadRun("r1"))
    }

    @Test
    fun aChangeThatSaysItDidNotHappenIsNotDone(): Unit = runBlocking {
        val outcome = Form.KaitCommits.step("r1") { debit(it, "r1"); throw ToolException("debit", "The account is closed.") }
        assertEquals("The account is closed.", assertIs<WriteOutcome.NotDone>(outcome).reason)
        assertEquals("This was not done: The account is closed.", outcome.forTheModel)
        assertEquals(0, changes("r1"))
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1"), repeated = false))
        assertFailsWith<ToolException> { Form.CallerCommits.step("r2") { throw ToolException("debit", "The account is closed.") } }
        assertNull(store().loadRun("r2"))
    }

    @Test
    fun aTransactionTheCallerRollsBackLeavesNeither(): Unit = runBlocking {
        assertFailsWith<IllegalStateException> {
            transaction { connection ->
                assertDone(store().transactionStepIn(connection, "r1", "debit", "1 cents") { debit(it, "r1") }, repeated = false)
                error("a later line of the method failed")
            }
        }
        assertEquals(0, changes("r1"))
        assertNull(store().loadRun("r1"))
        assertEquals(1L, assertDone(Form.CallerCommits.step("r1"), repeated = false))
    }

    @Test
    fun theAnswerKeepsItsType(): Unit = runBlocking {
        val first = store().transactionStep("r1", "debit", "1 cent") { Receipt("R-7", 1) }
        assertEquals(Receipt("R-7", 1), assertDone(first, repeated = false))
        val again = store().transactionStep<Receipt>("r1", "debit", "1 cent") { error("made again") }
        assertEquals(Receipt("R-7", 1), assertDone(again, repeated = true))
        val other = assertFailsWith<KaitConfigurationException> { store().transactionStep<Int>("r1", "debit", "1 cent") { error("made again") } }
        assertEquals("KAIT-E132", other.code)
    }

    @Test
    fun javaAndKotlinReadEachOthersAnswers(): Unit = runBlocking {
        val java = TransactionSteps(store())
        assertEquals(Receipt("R-7", 1), assertDone(java.step("r1", "debit", "1 cent", Receipt::class.java) { Receipt("R-7", 1) }, repeated = false))
        assertEquals(Receipt("R-7", 1), assertDone(store().transactionStep<Receipt>("r1", "debit", "1 cent") { error("made again") }, repeated = true))
        store().transactionStep("r2", "debit", "1 cent") { "booked" }
        val again = transaction { java.stepIn(it, "r2", "debit", "1 cent") { error("made again") } }
        assertEquals("booked", assertDone(again, repeated = true))
    }

    @TestFactory
    fun idsOfOtherWorkAreRefused(): List<DynamicTest> = eachForm { form ->
        form.step("r1")
        val otherContent = assertIs<WriteOutcome.NotDone>(form.step("r1", cents = 2) { error("ran") })
        assertContains(otherContent.reason, "with other content")
        store().saveRun("turn", RunStatus.Running, JsonObject(mapOf("messages" to JsonObject(emptyMap()))), RunSnapshot.NO_VERSION)
        val turn = assertIs<WriteOutcome.NotDone>(form.step("turn") { error("ran") })
        assertContains(turn.reason, "already holds a turn of an agent")
        store().recordedWrite("other", "send", "1 cents") { "sent" }
        assertContains(assertIs<WriteOutcome.NotDone>(form.step("other") { error("ran") }).reason, "already holds step 'send'")
        assertEquals(1, changes("r1"))
    }

    /** So whoever reads runs, an earlier version too, reads this one as it reads those. */
    @Test
    fun itsRowsAreThoseOfARecordedWrite(): Unit = runBlocking {
        val store = store()
        store.transactionStep("r1", "debit", "1 cents") { 1L }
        store.recordedWrite("r2", "debit", "1 cents") { 1L }
        assertEquals(rowsOf("r2"), rowsOf("r1"))
        assertEquals(1L, assertDone(store.recordedWrite<Long>("r1", "debit", "1 cents") { error("made again") }, repeated = true))
        assertEquals(1L, assertDone(store.transactionStep<Long>("r2", "debit", "1 cents") { error("made again") }, repeated = true))
        val events = store.runRecord("r1").getValue("events").toString()
        assertEquals(listOf("run.created", "step.started", "step.completed", "run.finished"), Regex("\"kind\":\"([a-z.]+)\"").findAll(events).map { it.groupValues[1] }.toList())
    }

    /** The rows of [run] in the tables of runs and steps, as text without times and, for a store with a codec, decoded. */
    private fun rowsOf(run: String): List<String> = newDataSource().connection.use { connection ->
        connection.createStatement().use { statement ->
            fun rows(sql: String, columns: Int, read: (List<String?>) -> String) = statement.executeQuery(sql).use { row ->
                buildList { while (row.next()) add(read((1..columns).map { row.getString(it) })) }
            }
            val prefix = database.prefix
            rows("SELECT version, status, payload FROM ${prefix}runs WHERE run_id = '$run'", 3) { (version, status, payload) ->
                "$version $status ${plainText(payload!!, "runs", "payload", run)}"
            } + rows("SELECT step_id, step_version, state, run_version, tool, idempotency_key, outcome, output, payload FROM ${prefix}steps WHERE run_id = '$run'", 9) {
                "${it.dropLast(1)} ${plainText(it.last()!!, "steps", "payload", run, it[0]!!, it[1]!!)}"
            }
        }
    }

    @TestFactory
    fun ofTwoAtOnceOneRunsAndTheOtherReads(): List<DynamicTest> = eachForm { form ->
        val ran = AtomicInteger()
        val inBlock = CountDownLatch(1)
        val go = CountDownLatch(1)
        val first = async(Dispatchers.IO) {
            form.step("r1") { connection ->
                ran.incrementAndGet()
                debit(connection, "r1").also {
                    inBlock.countDown()
                    check(go.await(30, TimeUnit.SECONDS))
                }
            }
        }
        check(inBlock.await(30, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { form.step("r1") { ran.incrementAndGet(); debit(it, "r1") } }
        delay(200)
        go.countDown()
        assertEquals(1L, assertDone(first.await(), repeated = false))
        assertEquals(1L, assertDone(second.await(), repeated = true))
        assertEquals(1, ran.get())
        assertEquals(1, changes("r1"))
    }

    @Test
    fun manyAtOnceMakeOneChange(): Unit = runBlocking {
        val outcomes = (1..8).map { async(Dispatchers.IO) { Form.KaitCommits.step("r1") } }.awaitAll()
        assertEquals(1, outcomes.count { !(it as WriteOutcome.Done).repeated }, "$outcomes")
        assertEquals(1, changes("r1"))
    }

    @Test
    fun anAbortedTransactionRunsAgainFiveTimesInAll(): Unit = runBlocking {
        val tries = AtomicInteger()
        val outcome = Form.KaitCommits.step("r1") { connection ->
            debit(connection, "r1").also { if (tries.incrementAndGet() < 5) throw IllegalStateException("wrapped by a framework", aborted) }
        }
        assertEquals(1L, assertDone(outcome, repeated = false))
        assertEquals(5, tries.get())

        tries.set(0)
        val refused = assertFailsWith<ExecutionConflictException> { Form.KaitCommits.step("r2") { tries.incrementAndGet(); throw aborted } }
        assertEquals("KAIT-E126", refused.code)
        assertEquals(5, tries.get())
        assertEquals(0, changes("r2"))
        assertNull(store().loadRun("r2"))
    }

    @Test
    fun aCommitTheDatabaseAbortsRunsAgain(): Unit = runBlocking {
        val commits = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql == WatchedDataSource.COMMIT && commits.incrementAndGet() < 3) throw aborted }
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1", watched.dataSource), repeated = false))
        assertEquals(3, commits.get())
        assertEquals(1, changes("r1"))
    }

    @Test
    fun theCallersTransactionIsNeverTriedAgain(): Unit = runBlocking {
        val tries = AtomicInteger()
        val thrown = aborted
        assertSame(thrown, assertFailsWith<SQLException> { Form.CallerCommits.step("r1") { tries.incrementAndGet(); throw thrown } })
        assertEquals(1, tries.get())

        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if ("INSERT INTO ${database.prefix}steps" in sql) throw aborted }
        val failure = assertFailsWith<StoreConnectionException> { Form.CallerCommits.step("r1", watched.dataSource) }
        assertContains(failure.message.orEmpty(), "because of another transaction while step 'debit' of run 'r1' was recorded in your transaction")
        assertNull(store().loadRun("r1"))
    }

    @Test
    fun theCallersTransactionIsLeftToTheCaller(): Unit = runBlocking {
        val calls = mutableListOf<String>()
        newDataSource().connection.use { connection ->
            connection.autoCommit = false
            val watched = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                calls += method.name
                try {
                    method.invoke(connection, *args.orEmpty())
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            } as Connection
            assertDone(store().transactionStepIn(watched, "r1", "debit", "1 cents") { debit(it, "r1") }, repeated = false)
            assertDone(store().transactionStepIn<Long>(watched, "r1", "debit", "1 cents") { error("made again") }, repeated = true)
            assertFailsWith<IllegalStateException> { store().transactionStepIn<Long>(watched, "r2", "debit", "1 cents") { error("no") } }
            assertEquals(setOf("getAutoCommit", "isReadOnly", "prepareStatement"), calls.toSet())
            assertEquals(0, changes("r1"))
            connection.rollback()
        }
        assertEquals(0, changes("r1"))
        assertEquals(1L, assertDone(Form.CallerCommits.step("r1"), repeated = false), "nothing of it is remembered")
    }

    @Test
    fun aCommitThatNeverArrivedIsMadeAgain(): Unit = runBlocking {
        val ran = AtomicInteger()
        val commits = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql == WatchedDataSource.COMMIT && commits.incrementAndGet() == 1) throw broken }
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1", watched.dataSource) { ran.incrementAndGet(); debit(it, "r1") }, repeated = false))
        assertEquals(2, ran.get())
        assertEquals(1, changes("r1"))
    }

    @Test
    fun aCommitWhoseAnswerIsLostIsFoundAndNotMadeAgain(): Unit = runBlocking {
        val ran = AtomicInteger()
        val commits = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.after = { _, sql -> if (sql == WatchedDataSource.COMMIT && commits.incrementAndGet() == 1) throw broken }
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1", watched.dataSource) { ran.incrementAndGet(); debit(it, "r1") }, repeated = false))
        assertEquals(1, ran.get())
        assertEquals(1, changes("r1"))
    }

    @Test
    fun aDatabaseThatStaysAwayAfterACommitLeavesItUnknownUntilTheNextCall(): Unit = runBlocking {
        var down = false
        val watched = WatchedDataSource(newDataSource())
        watched.after = { _, sql -> if (sql == WatchedDataSource.COMMIT) { down = true; throw broken } }
        watched.before = { _, _ -> if (down) throw broken }
        val outcome = assertIs<WriteOutcome.Unknown>(Form.KaitCommits.step("r1", watched.dataSource))
        assertIs<UnknownWhy.CheckFailed>(outcome.why)
        assertEquals("r1:debit@1", outcome.key)
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1") { error("made again") }, repeated = true))
        assertEquals(1, changes("r1"))
    }

    @Test
    fun aConnectionThatBreaksBeforeTheCommitStoresNothing(): Unit = runBlocking {
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if ("UPDATE ${database.prefix}steps" in sql) throw broken }
        val failure = assertFailsWith<StoreConnectionException> { Form.KaitCommits.step("r1", watched.dataSource) }
        assertContains(failure.message.orEmpty(), "Nothing of this call is stored")
        assertEquals(0, changes("r1"))
        assertNull(store().loadRun("r1"))
    }

    @Test
    fun aCommitTheDatabaseRefusesIsThrownAsItSaidIt(): Unit = runBlocking {
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> if (sql == WatchedDataSource.COMMIT) throw SQLException("a deferred constraint", "23503") }
        assertEquals("a deferred constraint", assertFailsWith<SQLException> { Form.KaitCommits.step("r1", watched.dataSource) }.message)
        assertEquals(0, changes("r1"))
        assertNull(store().loadRun("r1"))
    }

    /** The one way to an open step: the caller caught what the block threw and committed the rest. */
    @Test
    fun aTransactionCommittedAfterAFailureLeavesTheStepOpen(): Unit = runBlocking {
        transaction { connection ->
            runCatching { store().transactionStepIn<Long>(connection, "r1", "debit", "1 cents") { debit(it, "r1"); error("after the change") } }
        }
        assertEquals(1, changes("r1"))
        for (form in Form.entries) {
            val open = assertIs<WriteOutcome.Unknown>(form.step("r1") { error("made again") })
            assertEquals(UnknownWhy.NoCheck, open.why)
            assertEquals("r1:debit@1", open.key)
        }
        store().reconcileCompleted("r1", store().loadRun("r1")!!.outcomeUnknown.single().step, 1L)
        assertEquals(1L, assertDone(Form.KaitCommits.step("r1") { error("made again") }, repeated = true))
    }

    @TestFactory
    fun aRunAnotherWorkerHoldsIsStillRunning(): List<DynamicTest> = eachForm { form ->
        val store = store()
        store.withRunLease("r1") {
            val outcome = assertIs<WriteOutcome.Unknown>(async(Dispatchers.IO) { form.step("r1") { error("ran") } }.await())
            assertEquals(UnknownWhy.StillRunning, outcome.why)
            assertTrue(outcome.leaseUntil!! > Instant.now().minusSeconds(5))
        }
        // The id is reserved for a leased run now, and nobody holds it.
        assertEquals(1L, assertDone(form.step("r1"), repeated = false))
        assertEquals(1, changes("r1"))
        assertEquals(1L, assertDone(store.recordedWrite<Long>("r1", "debit", "1 cents") { error("made again") }, repeated = true))
    }

    @TestFactory
    fun aRunThisCallHoldsAlreadyIsRefused(): List<DynamicTest> = eachForm { form ->
        val store = store()
        suspend fun step(runId: String, block: (Connection) -> Long) = when (form) {
            Form.KaitCommits -> store.transactionStep(runId, "debit", "1 cents", block)
            Form.CallerCommits -> transaction { store.transactionStepIn(it, runId, "debit", "1 cents", block) }
        }
        store.withRunLease("r1") {
            store.withRunLease("other") {
                val outcome = step("r1") { error("ran") }
                assertContains(assertIs<WriteOutcome.NotDone>(outcome).reason, "is open around this call")
                assertDone(step("r2") { debit(it, "r2") }, repeated = false)
            }
        }
        assertNull(leaseOnThread.get())
        assertDone(step("r1") { debit(it, "r1") }, repeated = false)
    }

    /** Nobody can take the lease while the transaction is open, so a block that outlasts it loses nothing. */
    @TestFactory
    fun aFailedTryUnderALeaseIsFollowedByTheNextVersion(): List<DynamicTest> = eachForm { form ->
        store().recordedWrite<Long>("r1", "debit", "1 cents") { throw ToolException("debit", "not today") }
        val store = store().apply { leaseTiming = LeaseTiming(ttlMillis = 50) }
        val block = { connection: Connection -> Thread.sleep(120); debit(connection, "r1") }
        val outcome = when (form) {
            Form.KaitCommits -> store.transactionStep("r1", "debit", "1 cents", block)
            Form.CallerCommits -> transaction { store.transactionStepIn(it, "r1", "debit", "1 cents", block) }
        }
        assertEquals(1L, assertDone(outcome, repeated = false))
        assertEquals(listOf(1, 2), store.loadRun("r1")!!.steps.map { it.step.version })
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        store.runRecord("r1")
    }

    @Test
    fun aConnectionInAutoCommitModeIsRefused(): Unit = runBlocking {
        newDataSource().connection.use { connection ->
            val failure = assertFailsWith<KaitConfigurationException> { store().transactionStepIn<Long>(connection, "r1", "debit", "1") { error("ran") } }
            assertEquals("KAIT-E257", failure.code)
            assertContains(failure.message.orEmpty(), "auto-commit mode")
            assertContains(failure.message.orEmpty(), "DataSourceUtils.getConnection(dataSource)")
        }
        assertNull(store().loadRun("r1"))
    }

    @Test
    fun aReadOnlyConnectionIsRefused(): Unit = runBlocking {
        val source = newDataSource()
        if (source is SQLiteDataSource) source.config = SQLiteConfig().apply { setReadOnly(true) }
        source.connection.use { connection ->
            if (source !is SQLiteDataSource) connection.isReadOnly = true
            connection.autoCommit = false
            val failure = assertFailsWith<KaitConfigurationException> { store().transactionStepIn<Long>(connection, "r1", "debit", "1") { error("ran") } }
            assertEquals("KAIT-E257", failure.code)
            assertContains(failure.message.orEmpty(), "read-only")
        }
    }

    @Test
    fun aDatabaseWithoutTheTablesIsRefused(): Unit = runBlocking {
        val inside = assertFailsWith<KaitConfigurationException> {
            transaction(database.otherDataSource()) { store().transactionStepIn<Long>(it, "r1", "debit", "1") { error("ran") } }
        }
        val alone = assertFailsWith<KaitConfigurationException> { store(database.otherDataSource()).transactionStep<Long>("r1", "debit", "1") { error("ran") } }
        for (failure in listOf(inside, alone)) {
            assertEquals("KAIT-E257", failure.code)
            assertContains(failure.message.orEmpty(), "There is no table ${database.prefix}runs")
            assertContains(failure.message.orEmpty(), "createSchema()")
        }
    }

    @Test
    fun theTablesOfAnotherDatabaseAreRefused(): Unit = runBlocking {
        val store = store().apply { createSchema() }
        store(database.otherDataSource()).createSchema()
        val failure = assertFailsWith<KaitConfigurationException> {
            transaction(database.otherDataSource()) { store.transactionStepIn<Long>(it, "r1", "debit", "1") { error("ran") } }
        }
        assertEquals("KAIT-E257", failure.code)
        assertContains(failure.message.orEmpty(), "another database")
        assertNull(store(database.otherDataSource()).loadRun("r1"))
    }

    @Test
    fun blankIdsAreRefused(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { store().transactionStep(" ", "debit", "1") { 1L } }
        assertFailsWith<IllegalArgumentException> { transaction { store().transactionStepIn(it, "r1", "", "1") { 1L } } }
    }
}

class SqliteTransactionStepTest : TransactionStepTest() {
    override val database = TransactionStepDatabase.Sqlite()
}

class PostgresTransactionStepTest : TransactionStepTest() {
    override val database = TransactionStepDatabase.Postgres()

    /** Two sessions at each level that aborts one of two writers: the retry reads what the other recorded. */
    @Test
    fun twoAtOnceAtALevelThatAborts(): Unit = runBlocking {
        for (isolation in listOf("repeatable read", "serializable")) repeat(5) { round ->
            val run = "$isolation $round"
            val outcomes = (1..2).map {
                async(Dispatchers.IO) { Form.KaitCommits.step(run, PostgresTestDatabase.dataSource(isolation)) }
            }.awaitAll()
            assertEquals(1, outcomes.count { !(it as WriteOutcome.Done).repeated }, "$outcomes")
            assertEquals(1, changes(run))
        }
    }

    @Test
    fun aRestoredDatabaseIsTheStoresOwnStill(): Unit = runBlocking {
        val store = store().apply { createSchema() }
        PostgresTestDatabase.dropTablesOf(database.prefix + "run")
        PostgresTestDatabase.dropTablesOf(database.prefix + "step")
        PostgresTestDatabase.dropTablesOf(database.prefix + "schema")
        store().createSchema()
        assertDone(transaction { store.transactionStepIn(it, "r1", "debit", "1 cents") { debit(it, "r1") } }, repeated = false)
    }
}
