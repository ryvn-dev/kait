@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.core.OpenWrite
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.settledBy
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.WorkerProcess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Writes a killed process of [release] left unknown: this build lists them and records who settled them, and the release
 * reads each end it recorded as an end without that, in the three forms such an end has. Behind a codec it refuses them
 * with [refusalOfEncoded].
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class SettledStepsReleaseTest internal constructor(private val release: ReleaseBeside, private val refusalOfEncoded: String) {
    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var released: WorkerProcess

    private val toolStep = StepKey("tool-call:0:0", 0)
    private val durableStep = StepKey("reserve", 1)

    @BeforeAll
    fun startTheRelease() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        released = storage.onBothVersions()
    }

    /** A process of the release on this database, whose tables it made and this build then moved. */
    private fun WorkerDatabase.onBothVersions(): WorkerProcess {
        val made = process(release.classpath, "released")
        made.must("createSchema")
        made.must("createOutside")
        val current = process(Build.Current, "current")
        current.must("migrateSchema")
        current.must("createSchema")
        return made
    }

    @AfterEach
    fun everyRecordReplays() = storage.replayEveryRecord()

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @Test
    fun `a tool call and a durable step settled as done go on in the release with that answer`(): Unit = runBlocking {
        leaveUnknown("done", "after a")
        val store = storage.store()
        assertEquals(listOf("note" to "note:done-turn:a", null to "done-scope:reserve@1"), openOf("done").map { it.toolName to it.unknown.key })
        assertTrue(openOf("done").all { it.unknown.since != null }, "the release stored when each write began")

        store.reconcileCompleted("done-turn", toolStep, "noted a", by = BY, note = NOTE)
        store.reconcileCompleted("done-scope", durableStep, "reserved a", by = BY, note = NOTE)

        assertSettled("done-turn", toolStep, setOf("v", "outcome", "text", "settled"))
        assertSettled("done-scope", durableStep, setOf("v", "result", "settled"))
        assertEquals("done: noted a", released.must("resume", "done-turn", "errand" to Errand.Note).text("text"))
        assertEquals("reserved a", released.must("scope", "done-scope").text("scope"))
        assertEquals(listOf("note:done-turn:a"), arrivals("done-turn"))
        assertEquals(listOf("reserve:done-scope:a"), arrivals("done-scope"))
        assertEquals(emptyList(), openOf("done"))
    }

    @Test
    fun `a tool call and a durable step settled as not done go on in the release as failed`(): Unit = runBlocking {
        leaveUnknown("lost", "before a")
        val store = storage.store()

        store.reconcileFailed("lost-turn", toolStep, "never arrived", by = BY, note = NOTE)
        store.reconcileFailed("lost-scope", durableStep, "never arrived", by = BY, note = NOTE)

        assertSettled("lost-turn", toolStep, setOf("v", "outcome", "text", "settled"))
        assertSettled("lost-scope", durableStep, setOf("v", "type", "message", "settled"))
        val told = released.must("resume", "lost-turn", "errand" to Errand.Note).text("text")
        assertTrue("never arrived" in told!!, told)
        assertFalse(BY in told || NOTE in told, told)
        assertEquals("KAIT-E127", released.ask("scope", "lost-scope").text("refused"))
        assertEquals(emptyList(), arrivals("lost-turn") + arrivals("lost-scope"))
    }

    @Test
    fun `behind a codec the names are not in the table, this build reads them and the release refuses the row whole`(): Unit = runBlocking {
        val own = WorkerDatabase(dialect)
        own.use {
            val release = own.onBothVersions()
            for (name in listOf("done", "lost")) leaveUnknown(name, "after a", own)
            val store = JdbcExecutionStore(own.database.dataSource(), dialect, own.database.prefix, codec = ScramblingCodec())

            store.reconcileCompleted("done-turn", toolStep, "noted a", by = BY, note = NOTE)
            store.reconcileCompleted("done-scope", durableStep, "reserved a", by = BY, note = NOTE)
            store.reconcileFailed("lost-turn", toolStep, "never arrived", by = BY, note = NOTE)
            store.reconcileFailed("lost-scope", durableStep, "never arrived", by = BY, note = NOTE)

            for (run in listOf("done-turn", "done-scope", "lost-turn", "lost-scope")) {
                val settled = assertNotNull(store.loadRun(run)!!.steps.single().settledBy, run)
                assertEquals(BY to NOTE, settled.by to settled.note)
                val stored = own.database.rows("SELECT * FROM ${own.database.prefix}steps WHERE run_id = ?", run).flatten().filterNotNull()
                assertFalse(stored.any { BY in it || NOTE in it }, "$stored")
                assertEquals(refusalOfEncoded, release.ask("view", run).text("refused"))
            }
        }
    }

    /**
     * Two runs of the release, killed at [place] of their one write: the turn [name]-turn and the run scope [name]-scope. Where
     * the release leases a turn, that lease is over.
     */
    private fun leaveUnknown(name: String, place: String, on: WorkerDatabase = storage) {
        on.victim("$name-turn").killAt(place, "start", "$name-turn", "errand" to Errand.Note)
        on.victim("$name-scope").killAt(place, "scope", "$name-scope")
        if (release.leasesEveryTurn) on.database.endLeases()
    }

    /** A process to be killed in a write. Where the release leases a turn its clock is behind, so that the lease the write itself has is over. */
    private fun WorkerDatabase.victim(name: String): WorkerProcess =
        process(release.classpath, name, behindSeconds = if (release.leasesEveryTurn) 3_600 else 0)

    private suspend fun openOf(name: String): List<OpenWrite> = storage.store().openWrites().filter { it.runId.startsWith("$name-") }

    private suspend fun assertSettled(run: String, step: StepKey, fields: Set<String>) {
        val record = storage.store().loadRun(run)!!.steps.single { it.step == step }
        assertEquals(BY to NOTE, record.settledBy?.let { it.by to it.note })
        val end = released.must("view", run).getValue("run").jsonObject.getValue("steps").jsonArray.single().jsonObject
        assertEquals(fields, end.getValue("result").jsonObject.keys, "the form the release has to read")
    }

    private fun arrivals(run: String): List<String> =
        released.must("story", run).getValue("arrivals").jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    private companion object {
        const val BY = "ann@acme"
        const val NOTE = "Asked the desk by telephone."
    }
}

/** 0.3.0-alpha.1 has no codec: an encoded row is no JSON object to it. */
abstract class SettledStepsEarlierReleaseTest : SettledStepsReleaseTest(ReleaseBeside.Earlier, refusalOfEncoded = "KAIT-E217")

/** The newest release knows an encoded row and says that its store has no codec for it. */
abstract class SettledStepsNewestReleaseTest : SettledStepsReleaseTest(ReleaseBeside.Newest, refusalOfEncoded = "KAIT-E259")

class SqliteSettledStepsEarlierReleaseTest : SettledStepsEarlierReleaseTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresSettledStepsEarlierReleaseTest : SettledStepsEarlierReleaseTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("0.3.0-alpha.1 on one database")
}

class SqliteSettledStepsNewestReleaseTest : SettledStepsNewestReleaseTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresSettledStepsNewestReleaseTest : SettledStepsNewestReleaseTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the newest release on one database")
}
