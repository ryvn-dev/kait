@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.StoredRunsWriter
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.goOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File
import java.time.Duration
import kotlin.test.assertEquals

/**
 * This build on databases a released version wrote (`:released-version:writeStoredRuns`): it reads every run as that
 * version read it, and continues it to the same answers, rows, events and writes outside.
 */
abstract class ReleasedRunsTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private val fileName get() = dialect.name.lowercase()

    @TestFactory
    fun readsAndContinuesEveryRunAsTheReleasedVersionDid(): List<DynamicTest> {
        prepareStorage()
        return releases().flatMap { release ->
            val manifest = Json.parseToJsonElement(File(release, "$fileName.json").readText()).jsonObject
            manifest.getValue("runs").jsonArray.map { it.jsonObject }.map { expected ->
                DynamicTest.dynamicTest("${release.name}: ${expected.text("run")}") {
                    assertTimeoutPreemptively(Duration.ofSeconds(60)) { compare(release, expected) }
                }
            }
        }
    }

    private fun compare(release: File, expected: JsonObject) {
        val storage = if (dialect == JdbcDialect.Sqlite) WorkerDatabase(dialect, StoredRunsWriter.PREFIX) else WorkerDatabase(dialect)
        storage.use {
            load(release, storage)
            storage.database.endLeases()
            val worker = Worker(storage.database, "reader", Duration.ZERO, answer = { error("Nothing stops this worker: $it") })
            val run = expected.text("run")!!
            assertEquals(DONE, worker.ask("migrateSchema"))
            assertEquals(DONE, worker.ask("createSchema"))

            assertEquals(expected["view"], worker.ask("view", run))
            assertEquals(expected["resumed"], JsonArray(goOn(worker, run, expected.text("errand")?.let(Errand::valueOf))))
            assertEquals(sinceChanged(run, expected.getValue("story").jsonObject), sinceChanged(run, worker.ask("story", run)))
        }
    }

    /**
     * [story] without the two things CHANGELOG.md says changed after 0.2.0-alpha.2: a write's step ends before the run's
     * record is told of its call, and a listener no longer hears of a child agent's call that a resume can still end.
     */
    private fun sinceChanged(run: String, story: JsonObject): JsonObject {
        val events = story.getValue("events").jsonArray.toMutableList()
        for (at in 1 until events.size) {
            if (events[at - 1] == CALL_MOVED && events[at] == STEP_ENDED) {
                events[at - 1] = STEP_ENDED
                events[at] = CALL_MOVED
            }
        }
        val heard = story.getValue("heard").jsonArray.filterNot { run == "child-write-in-flight" && it == CHILD_CALL_FAILED }
        return JsonObject(story + mapOf("events" to JsonArray(events), "heard" to JsonArray(heard)))
    }

    private fun load(release: File, storage: WorkerDatabase) {
        when (dialect) {
            JdbcDialect.Sqlite -> File(release, "$fileName.db").copyTo(storage.sqliteFile)
            JdbcDialect.PostgreSql -> PostgresTestDatabase.execute(
                File(release, "$fileName.sql").readText().replace(StoredRunsWriter.PREFIX, storage.database.prefix),
            )
        }
    }

    private fun releases(): List<File> =
        File(checkNotNull(javaClass.getResource("/released")).toURI()).listFiles(File::isDirectory)!!.sortedBy { it.name }

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.contentOrNull

    private companion object {
        val DONE = Json.parseToJsonElement("""{"done":true}""")
        val CALL_MOVED = JsonPrimitive("tool.moved")
        val STEP_ENDED = JsonPrimitive("step.completed")
        val CHILD_CALL_FAILED = JsonPrimitive("desk-1 Failed")
    }
}

class SqliteReleasedRunsTest : ReleasedRunsTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresReleasedRunsTest : ReleasedRunsTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the runs a released version stored")
}
