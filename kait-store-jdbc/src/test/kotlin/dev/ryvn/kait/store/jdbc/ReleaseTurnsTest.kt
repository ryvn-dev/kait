@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.WorkerProcess
import dev.ryvn.kait.store.jdbc.Build.Current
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

/**
 * A process on [release] and one on this build, which leases every turn, work on one database. What only one of the releases
 * does is in [EarlierReleaseTurnsTest] and [NewestReleaseTurnsTest].
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ReleaseTurnsTest internal constructor(private val release: ReleaseBeside) {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    protected lateinit var released: WorkerProcess
        private set
    protected lateinit var current: WorkerProcess
        private set

    @BeforeAll
    fun startAProcessOnEachVersion() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        released = releasedProcess("released")
        current = storage.process(Current, "current")
        released.must("createSchema")
        released.must("createOutside")
        current.must("migrateSchema")
        current.must("createSchema")
    }

    @AfterEach
    fun everyRecordReplays() = storage.replayEveryRecord()

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @Test
    fun aTurnTheReleasePausedEndsOnThisBuild() {
        val asked = approvalIds(released.must("start", "old-paused", "errand" to Errand.Payment))
        assertEquals("completed", current.must("resume", "old-paused", "errand" to Errand.Payment, "approve" to asked).text("turn"))
        assertFinished("old-paused", "done: paid a", "pay:old-paused:a")
    }

    @Test
    fun aTurnThisBuildLeasedEndsOnTheReleaseOnceItsLeaseIsOver() =
        assertEndsOnceItsLeaseIsOver("new-killed", owner = storage.process(Current, "killed-current"), other = released)

    @Test
    fun aTurnThisBuildPausedEndsOnTheRelease() {
        val asked = approvalIds(current.must("start", "new-paused", "errand" to Errand.Payment))
        assertEquals(true, leased("new-paused"))
        assertEquals("completed", released.must("resume", "new-paused", "errand" to Errand.Payment, "approve" to asked).text("turn"))
        assertFinished("new-paused", "done: paid a", "pay:new-paused:a")
    }

    protected fun releasedProcess(name: String): WorkerProcess = storage.process(release.classpath, name)

    /**
     * The turn [run] that [owner] leases is refused to [other] while [owner] lives, and goes on there once [owner] was killed
     * and its lease is over.
     */
    protected fun assertEndsOnceItsLeaseIsOver(run: String, owner: WorkerProcess, other: WorkerProcess) {
        val stopped = owner.ask("start", run, "errand" to Errand.Note, "stop" to "saved tools")
        assertEquals("saved tools", stopped.text("stopped"))
        assertEquals(true, leased(run))
        val refused = other.ask("resume", run, "errand" to Errand.Note)
        assertEquals("KAIT-E126" to "StepRunning", refused.text("refused") to refused.text("reason"), "its owner is alive")

        owner.kill()
        storage.database.endLeases()
        assertEquals("completed", other.must("resume", run, "errand" to Errand.Note).text("turn"))
        assertFinished(run, "done: noted a", "note:$run:a")
    }

    /** Whether the run's stored state says that it runs under leases. */
    protected fun leased(run: String): Boolean =
        current.must("view", run).getValue("run").jsonObject.getValue("state").jsonObject.text("leased") == "true"

    protected fun assertFinished(run: String, text: String, vararg writes: String) {
        for (worker in listOf(current, released)) {
            val story = worker.must("story", run)
            assertEquals("Finished", story.text("status"), "$story")
            assertEquals(text, story.getValue("conversation").jsonArray.last().jsonObject.text("text"))
            assertEquals(writes.toList(), story.getValue("arrivals").jsonArray.map { it.jsonPrimitive.content })
        }
    }

    private fun approvalIds(paused: JsonObject): List<String> =
        paused.getValue("pending").jsonArray.map { it.jsonObject.text("approvalId")!! }

    protected fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull
}

/** Beside 0.3.0-alpha.1, which runs a turn without child agents under no lease. */
abstract class EarlierReleaseTurnsTest : ReleaseTurnsTest(ReleaseBeside.Earlier) {

    @Test
    fun aTurnTheReleaseBeganWithoutALeaseEndsOnThisBuild() {
        releasedProcess("killed-release").killAt("saved tools", "start", "old-killed", "errand" to Errand.Note)
        assertEquals(false, leased("old-killed"))
        assertEquals("completed", current.must("resume", "old-killed", "errand" to Errand.Note).text("turn"))
        assertFinished("old-killed", "done: noted a", "note:old-killed:a")
        assertEquals(false, leased("old-killed"), "a turn keeps what it began with")
    }
}

/** Beside the newest release, which leases every turn as this build does. */
abstract class NewestReleaseTurnsTest : ReleaseTurnsTest(ReleaseBeside.Newest) {

    @Test
    fun aTurnTheReleaseLeasedEndsOnThisBuildOnceItsLeaseIsOver() =
        assertEndsOnceItsLeaseIsOver("old-killed", owner = releasedProcess("killed-release"), other = current)
}

class SqliteEarlierReleaseTurnsTest : EarlierReleaseTurnsTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresEarlierReleaseTurnsTest : EarlierReleaseTurnsTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("0.3.0-alpha.1 on one database")
}

class SqliteNewestReleaseTurnsTest : NewestReleaseTurnsTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresNewestReleaseTurnsTest : NewestReleaseTurnsTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the newest release on one database")
}
