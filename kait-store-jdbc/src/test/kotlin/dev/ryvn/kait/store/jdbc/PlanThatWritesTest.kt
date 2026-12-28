@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.time.Clock
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Acceptance scenario 13, a plan that writes: [PlanThatWrites] on each store, its process stopped at every change it
 * stores. A real killed JVM is in [TwoProcessTest].
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
abstract class PlanThatWritesTest {
    protected open fun prepareStorage() {}

    /** A store over new, empty storage. */
    protected abstract suspend fun newStore(clock: Clock): ExecutionStore

    @BeforeEach
    fun prepare() = prepareStorage()

    internal fun CrashTest.Process.plan(): PlanThatWrites = PlanThatWrites(store, system.asShop(), catalogue = oneByOne(store))

    internal fun CountingSystem.asShop(): Shop = object : Shop {
        override suspend fun write(key: String): String = act(key, "done")

        override suspend fun find(key: String): String? = this@asShop.find(key)
    }

    /**
     * A catalogue that answers a researcher once the answers of those before it are stored. All of them are asked side by
     * side, and their answers are stored in one order, so that a change has the same number in every round.
     */
    private fun oneByOne(store: ExecutionStore): suspend (String) -> String = { topic ->
        val before = PlanThatWrites.topics.takeWhile { it != topic }.map { "research/$it" }
        while (store.loadRun("office")?.steps.orEmpty().map { it.step.id }.containsAll(before).not()) delay(1)
        "$topic: fine"
    }

    @Test
    fun `a plan with parallel researchers and an approval that is stopped at any change goes on, writes once and ends`() = runBlocking<Unit> {
        lateinit var storage: ExecutionStore
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> newStore(clock).also { storage = it } },
            run = { plan().approveAndFinish() },
            restart = { plan().approveAndFinish() },
        ) { crash ->
            crash.returnedAfterRestart.getOrThrow()
            assertEquals(PlanThatWrites.writes, crash.system.effects, "each write once, in the order of the plan")
            val runs = storage.listRuns(100, null, null, null).map { checkNotNull(storage.loadRun(it.runId)) }
            assertEquals(3, runs.size, "the plan and one run for each of its two turns: ${runs.map { it.run.runId }}")
            assertTrue(runs.all { it.run.status == RunStatus.Finished }, "${runs.map { it.run.runId to it.run.status }}")
            assertTrue(runs.flatMap { it.steps }.none { it is StepRecord.Started }, "${runs.flatMap { it.steps }}")
            assertTrue(crash.storedAfterRestart!!.steps.all { it is StepRecord.Completed }, "${crash.storedAfterRestart!!.steps}")
        }
        println("${this@PlanThatWritesTest::class.simpleName}: ${points.size} points: ${points.filter { it.kind == CrashTest.Kind.StopBefore }.map { "${it.number} ${it.change} ${it.step?.id ?: "-"}" }}")
        val changes = points.map { it.change }.toSet()
        val expected = setOf(
            StorePoint.RunSave, StorePoint.RunFinish, StorePoint.StepStart, StorePoint.StepEnd, StorePoint.ApprovalRequest, StorePoint.ApprovalDecision,
        )
        assertEquals(emptySet(), expected - changes, "every kind of change was a point")
    }
}

class InMemoryPlanThatWritesTest : PlanThatWritesTest() {
    override suspend fun newStore(clock: Clock): ExecutionStore = InMemoryExecutionStore(clock = clock)

    @Test
    fun `no history of a plan with an approval writes twice or drops a write unsaid`() = runTest {
        verifyWrites(createStore = { newStore(it) }, app = { plan() }, keyLifetime = 24.hours) {
            call("start") { it.goOn() }
            call("approve") { it.approveAndFinish() }
            recover { if (store.loadRun("office") != null) it.goOn() }
            invariant("the shop gets each write of the plan at most once") {
                assertEquals(system.effects.distinct(), system.effects)
            }
        }
    }

    @Test
    fun `the researchers of a plan with an approval read side by side`() = runBlocking<Unit> {
        val asked = AtomicInteger()
        val all = CompletableDeferred<Unit>()
        val system = CountingSystem()
        val plan = PlanThatWrites(InMemoryExecutionStore(), system.asShop(), catalogue = { topic ->
            if (asked.incrementAndGet() == PlanThatWrites.topics.size) all.complete(Unit)
            all.await()
            "$topic: fine"
        })

        withTimeout(20.seconds) { plan.approveAndFinish() }

        assertEquals(PlanThatWrites.writes, system.effects)
    }
}

@Tag(ALSO_WITH_CODEC)
class SqlitePlanThatWritesTest : PlanThatWritesTest() {
    private val directory: File = Files.createTempDirectory("kait-plan-that-writes").toFile()
    private var stores = 0

    /**
     * A file that SQLite does not wait for the disk to hold: a whole plan is some two hundred transactions, a round is
     * about one plan, and nearly all of a round's time was that wait. The process of a round stops inside this JVM, so
     * no round reads a file that a disk lost a part of; [TwoProcessTest] kills a JVM on a file opened the usual way.
     */
    override suspend fun newStore(clock: Clock): ExecutionStore {
        val source = SQLiteDataSource().apply {
            url = "jdbc:sqlite:${File(directory, "${++stores}.db").path}"
            setSynchronous("OFF")
        }
        return JdbcExecutionStore(source, JdbcDialect.Sqlite, "kait_", clock).also { it.createSchema() }
    }

    @AfterEach
    fun deleteFiles() {
        directory.deleteRecursively()
    }
}

@Tag(ALSO_WITH_CODEC)
class PostgresPlanThatWritesTest : PlanThatWritesTest() {
    private val prefixes = mutableListOf<String>()
    private var connections: KeptConnections? = null

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the plan that writes on PostgreSQL")

    /**
     * Every round on tables of its own, all through the connections of one [KeptConnections]: the store takes a
     * connection for each transaction, and opening one for each was more than half of a round's time.
     */
    override suspend fun newStore(clock: Clock): ExecutionStore {
        val prefix = PostgresTestDatabase.uniqueName("kait_w") + "_"
        prefixes += prefix
        val source = connections ?: KeptConnections(PostgresTestDatabase.dataSource()).also { connections = it }
        return JdbcExecutionStore(source, JdbcDialect.PostgreSql, prefix, clock).also { it.createSchema() }
    }

    @AfterEach
    fun dropTables() {
        connections?.close()
        prefixes.forEach { prefix -> PostgresTestDatabase.dropTables(*Database.storeTables.map { prefix + it }.toTypedArray()) }
    }
}

/**
 * A data source that keeps the connections it is given back and hands them out again, as a pool does: one that comes
 * back in a transaction is rolled back and set to commit by itself, one that is closed underneath is dropped.
 */
private class KeptConnections(private val source: DataSource) : DataSource by source, AutoCloseable {
    private val idle = ConcurrentLinkedDeque<Connection>()

    override fun getConnection(): Connection = Kept(idle.pollFirst() ?: source.connection)

    override fun close() {
        while (true) (idle.pollFirst() ?: return).close()
    }

    private inner class Kept(private val real: Connection) : Connection by real {
        private val givenBack = AtomicBoolean()

        override fun close() {
            if (!givenBack.compareAndSet(false, true) || real.isClosed) return
            if (!real.autoCommit) {
                real.rollback()
                real.autoCommit = true
            }
            idle.addFirst(real)
        }
    }
}
