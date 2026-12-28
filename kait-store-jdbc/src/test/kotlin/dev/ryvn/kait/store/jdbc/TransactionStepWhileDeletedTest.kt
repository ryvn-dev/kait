@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The same request comes back while the record of its step is being deleted, with the deletion held before each of its
 * statements and before its commit. Until the deletion is committed the record stands, so the change is not made again.
 * The rows of a run go in one transaction that holds the row a step locks first, so no call sees a part of them gone.
 */
@Tag(ALSO_WITH_CODEC)
abstract class TransactionStepWhileDeletedTest : TransactionStepFixture() {

    @TestFactory
    fun aRequestThatComesBackDuringADeletion(): List<DynamicTest> {
        val statements = deletionStatements()
        assertTrue(statements.size > 5, "$statements")
        return Form.entries.flatMap { form ->
            listOf(false, true).flatMap { commits ->
                statements.indices.map { at ->
                    val end = if (commits) "is committed" else "is rolled back"
                    DynamicTest.dynamicTest("$form, held before ${at + 1} ${statements[at].take(40)}, which $end") {
                        // Tables of its own: a deletion takes the oldest finished run, which has to be the one asked for again.
                        dropTables()
                        createTables()
                        heldAt(at, commits, form)
                    }
                }
            }
        }
    }

    /** What one deletion of one finished run executes, in order, its commit last. */
    private fun deletionStatements(): List<String> = runBlocking {
        store().transactionStep("dry", "debit", "1 cent") { connection -> debit(connection, "dry") }
        val statements = mutableListOf<String>()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, sql -> statements += sql }
        assertEquals(1, store(watched.dataSource).deleteFinishedRuns(Instant.parse("2100-01-01T00:00:00Z"), 1))
        statements
    }

    private fun heldAt(at: Int, commits: Boolean, form: Form) = runBlocking {
        val run = "r1"
        assertEquals(1L, assertDone(form.step(run), repeated = false))
        val held = CompletableDeferred<Unit>()
        val go = CountDownLatch(1)
        val statement = AtomicInteger()
        val watched = WatchedDataSource(newDataSource())
        watched.before = { _, _ ->
            val now = statement.getAndIncrement()
            if (now == at) {
                held.complete(Unit)
                check(go.await(30, TimeUnit.SECONDS))
            }
            if (now >= at && !commits) throw SQLException("the deletion was cut off")
        }
        val deletion = async(Dispatchers.IO) { runCatching { store(watched.dataSource).deleteFinishedRuns(Instant.parse("2100-01-01T00:00:00Z"), 1) } }
        val again: Deferred<WriteOutcome<Long>>
        val answeredBefore: Boolean
        try {
            held.await()
            again = async(Dispatchers.IO) { form.step(run) }
            delay(150)
            answeredBefore = again.isCompleted
            assertEquals(1, changes(run), "the change was made again while its record was still there")
        } finally {
            go.countDown()
        }
        val deleted = withTimeout(30.seconds) { deletion.await() }
        val outcome = withTimeout(30.seconds) { again.await() }
        if (commits) assertEquals(1, deleted.getOrThrow()) else assertTrue(deleted.isFailure)
        assertEquals(!commits || !(outcome as WriteOutcome.Done).repeated, store().loadRun(run) != null, "the deletion was of another run")

        if (!commits || answeredBefore) {
            assertEquals(1L, assertDone(outcome, repeated = true))
            assertEquals(1, changes(run))
        } else {
            // The record was gone when the call began to look: by the rule of deleteFinishedRuns the id is a new one.
            val made = (outcome as WriteOutcome.Done).repeated.not()
            assertEquals(if (made) 2 else 1, changes(run))
        }
    }
}

class SqliteTransactionStepWhileDeletedTest : TransactionStepWhileDeletedTest() {
    override val database = TransactionStepDatabase.Sqlite()
}

class PostgresTransactionStepWhileDeletedTest : TransactionStepWhileDeletedTest() {
    override val database = TransactionStepDatabase.Postgres()
}
