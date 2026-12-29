@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.WriteScenario
import dev.ryvn.kait.test.verifyEffects
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What `verifyWrites` sees when the change and the record of its step share a transaction: `CountingSystem.database` counts a
 * row when its transaction commits, and the commit is where the process stops and the connection breaks.
 */
@Tag(ALSO_WITH_CODEC)
abstract class TransactionStepVerifiedTest : TransactionStepFixture() {

    private val rows get() = "SELECT run_id FROM $changesTable"

    private fun CrashTest.Process.own(): DataSource = system.database(newDataSource(), rows)

    private fun CrashTest.Process.steps(own: DataSource) = JdbcExecutionStore(own, database.dialect, database.prefix, clock)

    /** [scenario] over new tables for each history. */
    private fun <A> verify(app: suspend CrashTest.Process.() -> A, budget: Int = 60, scenario: WriteScenario<A>.() -> Unit) = runBlocking {
        verifyWrites(
            createStore = { clock ->
                dropTables()
                createTables()
                JdbcExecutionStore(newDataSource(), database.dialect, database.prefix, clock)
            },
            app = app,
            budget = budget,
            scenario = scenario,
        )
    }

    /** A service without an agent: one method, one transaction, and a second line in it that can be cut off as well. */
    private inner class Desk(private val form: Form, private val steps: JdbcExecutionStore, private val own: DataSource) {
        suspend fun debit(run: String): Long = when (form) {
            Form.KaitCommits -> steps.transactionStep(run, "debit", "1 cents") { debit(it, run) }
            Form.CallerCommits -> transaction(own) { connection ->
                steps.transactionStepIn(connection, run, "debit", "1 cents") { debit(it, run) }
            }
        }.let { (it as? WriteOutcome.Done)?.value ?: error("not done: $it") }
    }

    @TestFactory
    fun aStepInTheTransactionMakesOneChangeWhereverItIsCut(): List<DynamicTest> = eachForm { form ->
        verify({ own().let { Desk(form, steps(it), it) } }) {
            call("debit") { it.debit("r1") }
            call("the same request again") { it.debit("r1") }
            call("another") { it.debit("r2") }
            invariant("each change is there one time") { assertEquals(1 to 1, changes("r1") to changes("r2")) }
        }
    }

    /** The same service on a database that stops it at each of its commits, those of the step's own table among them. */
    @TestFactory
    fun aStepInTheTransactionAnswersTheSameWhereverItIsStopped(): List<DynamicTest> = eachForm { form ->
        verify({ stopping(newDataSource(), rows).let { Desk(form, steps(it), it) } }) {
            call("debit") { it.debit("r1") }
            call("the same request again") { it.debit("r1") }
            invariant("the change is there one time") { assertEquals(1, changes("r1")) }
        }
    }

    /** The step looks for its record in the same call when its commit fails. In a transaction of the caller the next request does. */
    @TestFactory
    fun aCommitWhoseAnswerIsLostIsLookedUp(): List<DynamicTest> = eachForm { form ->
        for (history in listOf("lost@commit#1", "unsent@commit#1")) {
            assertEquals(if (form == Form.KaitCommits) 1 else 2, asked(form, history), history)
        }
    }

    /** A repeat only reads the record, so a commit of it that fails has nothing to lose, and the record is read again. */
    @Test
    fun aRepeatWhoseCommitFailsReadsTheRecordAgain() = runBlocking {
        for (fault in listOf("lost", "unsent")) {
            assertEquals(2, asked(Form.KaitCommits, "stop-after@commit#1 + $fault@commit#2"), "$fault: the one that was stopped, and its repeat")
        }
    }

    /** How often the caller of a desk on the step asks in [history] until it is answered. */
    private suspend fun asked(form: Form, history: String): Int {
        var asked = 0
        verifyEffects(
            app = {
                val own = stopping(kept { asked = 0; dropTables(); createTables(); newDataSource() }, rows)
                Desk(form, JdbcExecutionStore(own, database.dialect, database.prefix, clock), own)
            },
            replay = listOf(history),
            budget = 0,
        ) {
            call("debit") { asked++; it.debit("r1") }
            invariant("the change is there one time") { assertEquals(1, changes("r1")) }
        }
        return asked
    }

    /** The same service without a record finds nothing to look at when the answer to its commit is lost. */
    @Test
    fun withoutTheStepTheSecondChangeIsFound() {
        val found = assertFailsWith<AssertionError> {
            verify({ own() }) { call("debit") { own -> transaction(own) { debit(it, "r1") } } }
        }.message.orEmpty()
        assertContains(found, "one idempotency key takes effect once", ignoreCase = true)
        assertContains(found, "lost@commit#1")
        assertContains(found, "a row with key \"r1\" was committed 2 times")
        assertContains(found, "transactionStep of kait-store-jdbc")
    }

    /**
     * The commit of a method fails and its caller asks again. Counted by its row the change is one. `act` counts at once, for a
     * system outside the transaction, so with it the change that was rolled back is counted too, and reported.
     */
    @Test
    fun aChangeWhoseCommitFailedIsNoEffect() {
        fun search(counted: Boolean) = verify({ own() }, budget = 6) {
            call("debit") { own ->
                transaction(own) { connection ->
                    if (!counted) runBlocking { system.act("act-r1") }
                    val done = steps(own).transactionStepIn(connection, "r1", "debit", "1 cents") { debit(it, "r1") }
                    check(done is WriteOutcome.Done)
                }
            }
        }
        search(counted = true)
        val found = assertFailsWith<AssertionError> { search(counted = false) }.message.orEmpty()
        assertContains(found, "key \"act-r1\" took effect 2 times")
    }

    @Test
    fun aRowCountsWhenItIsCommitted() {
        val system = CountingSystem()
        val own = system.database(newDataSource(), rows)
        assertFailsWith<IllegalStateException> { transaction(own) { debit(it, "r1"); error("a later line of the method failed") } }
        assertEquals(emptyList(), system.effects)
        transaction(own) { debit(it, "r1") }
        assertEquals(listOf("r1"), system.effects)
        own.connection.use { debit(it, "r2") }
        assertEquals(listOf("r1", "r2"), system.effects, "a statement in auto-commit mode is a commit")
        newDataSource().connection.use { debit(it, "r3") }
        transaction(own) { it.createStatement().use { statement -> statement.execute("DELETE FROM $changesTable WHERE run_id = 'r3'") } }
        assertEquals(listOf("r1", "r2"), system.effects)
    }

    @Serializable
    private data class Debit(val order: String)

    /** An agent whose write tool makes its change with a transaction step, under the key of its call. */
    private inner class Orders(private val store: ExecutionStore, private val steps: JdbcExecutionStore) {
        private val agent = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("debit", """{"order":"o1"}"""), FakeStep.reply("Debited."))
            executionStore = store
            tools {
                writeTool<Debit>("debit", "Debits an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { debit, _ -> "debit-${debit.order}" }) { debit, _, key ->
                    when (val outcome = steps.transactionStep(key, "debit", debit.order) { debit(it, key) }) {
                        is WriteOutcome.Done -> "${outcome.value}"
                        is WriteOutcome.NotDone -> throw ToolException("debit", outcome.reason)
                        is WriteOutcome.Unknown -> error("not known: ${outcome.why}")
                    }
                }
            }
        }

        /** Begins or goes on with [run]. The record of the step says whether an open write happened, so nothing stays unknown. */
        suspend fun goOn(run: String) {
            while (true) {
                try {
                    if (store.loadRun(run) == null) agent.start("Debit o1.", runId = run, owner = null) else agent.resume(run, owner = null)
                    return
                } catch (e: ExecutionConflictException) {
                    if (e.reason == ExecutionConflictReason.RunFinished) return
                    if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
                    if (steps.loadRun("debit-o1") != null) store.reconcileCompleted(run, e.step!!, "1") else store.reconcileFailed(run, e.step!!, "not debited")
                }
            }
        }
    }

    @Test
    fun aToolWithSuchAStepWritesOneTimeWhereverItsTurnIsCut() = verify({ own().let { Orders(store, steps(it)) } }, budget = 45) {
        call("debit") { it.goOn("turn-1") }
        recover { if (store.loadRun("turn-1") != null) it.goOn("turn-1") }
        invariant("at most one change is there") { assertTrue(changes("debit-o1") <= 1) }
    }

    /** An agent and the commits of its tool in one search: faults of the store and stops at the database, and pairs of them. */
    @Test
    fun aToolIsStoppedAtTheCommitsOfItsDatabaseToo() = verify({ stopping(newDataSource(), rows).let { Orders(store, steps(it)) } }, budget = 45) {
        call("debit") { it.goOn("turn-1") }
        recover { if (store.loadRun("turn-1") != null) it.goOn("turn-1") }
        invariant("at most one change is there") { assertTrue(changes("debit-o1") <= 1) }
    }
}

class SqliteTransactionStepVerifiedTest : TransactionStepVerifiedTest() {
    override val database = TransactionStepDatabase.Sqlite()
}

class PostgresTransactionStepVerifiedTest : TransactionStepVerifiedTest() {
    override val database = TransactionStepDatabase.Postgres()
}
