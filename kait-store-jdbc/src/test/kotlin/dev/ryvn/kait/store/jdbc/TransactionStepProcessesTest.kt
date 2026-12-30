@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.Stops
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.WorkerProcess
import dev.ryvn.kait.store.jdbc.Build.Current
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.sql.Connection
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals

/** A [Worker] process whose commands make one change with a transaction step, and which can be stopped at its commit. */
internal object TransactionStepWorker {
    const val IN_THE_BLOCK = "in the block"
    const val BEFORE_COMMIT = "before the commit"
    const val AFTER_COMMIT = "after the commit"

    private lateinit var database: Database

    @JvmStatic
    fun main(args: Array<String>) {
        database = Database(JdbcDialect.valueOf(args[0]), System.getenv(Worker.URL_VARIABLE), args[1])
        Worker.serve(args, desk = ::StepDesk)
    }

    fun insert(database: Database, connection: Connection, run: String): String {
        connection.prepareStatement("INSERT INTO ${database.prefix}app_changes (run_id) VALUES (?)").use {
            it.setString(1, run)
            it.executeUpdate()
        }
        return "changed $run"
    }

    private class StepDesk(store: RunLeases, conversations: ConversationStore, outside: Outside, worker: String, private val stops: Stops) :
        Desk(store, conversations, outside, worker, stops) {

        private val source: DataSource = WatchedDataSource(database.dataSource()).also { watched ->
            watched.before = { _, sql -> if (sql == WatchedDataSource.COMMIT) stops.pass(BEFORE_COMMIT) }
            watched.after = { _, sql -> if (sql == WatchedDataSource.COMMIT) stops.pass(AFTER_COMMIT) }
        }.dataSource
        private val steps = JdbcExecutionStore(source, database.dialect, database.prefix)

        override suspend fun does(what: String, runId: String): JsonObject {
            val change: (Connection) -> String = { connection -> insert(database, connection, runId).also { stops.pass(IN_THE_BLOCK) } }
            val outcome = when (TransactionStepFixture.Form.valueOf(what)) {
                TransactionStepFixture.Form.KaitCommits -> steps.transactionStep(runId, "change", "one row", change)
                TransactionStepFixture.Form.CallerCommits -> source.connection.use { connection ->
                    connection.autoCommit = false
                    steps.transactionStepIn(connection, runId, "change", "one row", change).also { connection.commit() }
                }
            }
            return buildJsonObject {
                put("outcome", outcome::class.java.simpleName)
                if (outcome is WriteOutcome.Done) {
                    put("value", outcome.value)
                    put("repeated", outcome.repeated)
                }
            }
        }
    }
}

/** A step in the application's transaction, among processes: one that is killed, and one on each release that runs beside this build. */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class TransactionStepProcessesTest {
    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var released: Map<ReleaseBeside, WorkerProcess>
    private val table get() = "${storage.database.prefix}app_changes"

    @BeforeAll
    fun createTables() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        released = ReleaseBeside.entries.associateWith { storage.process(it.classpath, it.name) }
        released.getValue(ReleaseBeside.Earlier).must("createSchema")
        released.getValue(ReleaseBeside.Earlier).must("createOutside")
        runBlocking {
            storage.store().migrateSchema()
            storage.store().createSchema()
        }
        storage.database.update("CREATE TABLE $table (run_id TEXT NOT NULL)")
    }

    @AfterAll
    fun endTheProcesses() {
        if (!::storage.isInitialized) return
        storage.database.update("DROP TABLE IF EXISTS $table")
        storage.close()
    }

    @TestFactory
    fun aProcessThatIsKilledLeavesTheChangeAndItsRecordOrNeither(): List<DynamicTest> =
        TransactionStepFixture.Form.entries.flatMap { form ->
            listOf(TransactionStepWorker.IN_THE_BLOCK, TransactionStepWorker.BEFORE_COMMIT, TransactionStepWorker.AFTER_COMMIT).map { place ->
                DynamicTest.dynamicTest("$form, killed $place") {
                    val run = "$form $place".replace(' ', '-')
                    process("victim").killAt(place, form.name, run)
                    val committed = place == TransactionStepWorker.AFTER_COMMIT
                    assertEquals(if (committed) 1 else 0, changes(run))

                    val next = process("next")
                    for (repeated in listOf(committed, true)) {
                        val answer = next.must(form.name, run)
                        assertEquals("changed $run" to "$repeated", answer.text("value") to answer.text("repeated"), "$answer")
                        assertEquals(1, changes(run))
                    }
                }
            }
        }

    @TestFactory
    fun aReleaseReadsTheStepAsItsOwn() = withEachRelease { release, name ->
        val run = "made-here-$name"
        runBlocking { storage.store().transactionStep(run, "reserve", "a") { "reserved a" } }
        assertEquals("reserved a", release.must("scope", run).text("scope"))
        assertEquals(emptyList(), arrivals(run), "its block did not run")
    }

    @TestFactory
    fun aStepOfAReleaseIsNotMadeAgain() = withEachRelease { release, name ->
        val run = "made-there-$name"
        release.must("scope", run)
        assertEquals(1, arrivals(run).size)
        val outcome = runBlocking { storage.store().transactionStep<String>(run, "reserve", "a") { error("This step is done.") } }
        assertEquals("reserved a" to true, (outcome as WriteOutcome.Done).let { it.value to it.repeated })
    }

    private fun withEachRelease(test: (WorkerProcess, String) -> Unit): List<DynamicTest> =
        released.map { (release, worker) -> DynamicTest.dynamicTest("$release") { test(worker, release.name) } }

    private fun process(name: String): WorkerProcess = storage.process(Current, name, mainClass = TransactionStepWorker::class.java.name)

    private fun changes(run: String): Int = storage.database.rows("SELECT run_id FROM $table WHERE run_id = ?", run).size

    private fun arrivals(run: String) = storage.database.rows("SELECT * FROM ${storage.database.prefix}arrivals").filter { run in it }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.content
}

class SqliteTransactionStepProcessesTest : TransactionStepProcessesTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresTransactionStepProcessesTest : TransactionStepProcessesTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("a step in the caller's transaction, among processes")
}
