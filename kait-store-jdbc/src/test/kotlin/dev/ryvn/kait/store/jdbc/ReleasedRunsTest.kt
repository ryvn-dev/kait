@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Errand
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

    @TestFactory
    fun readsAndContinuesEveryRunAsTheReleasedVersionDid(): List<DynamicTest> {
        prepareStorage()
        return ReleasedRuns.all.flatMap { release ->
            val manifest = Json.parseToJsonElement(File(release, "${dialect.name.lowercase()}.json").readText()).jsonObject
            manifest.getValue("runs").jsonArray.map { it.jsonObject }.map { expected ->
                DynamicTest.dynamicTest("${release.name}: ${expected.text("run")}") {
                    assertTimeoutPreemptively(Duration.ofSeconds(60)) { compare(release, expected) }
                }
            }
        }
    }

    private fun compare(release: File, expected: JsonObject) {
        WorkerDatabase(dialect).use { storage ->
            storage.restore(release)
            storage.database.endLeases()
            val worker = Worker(storage.database, "reader", Duration.ZERO, answer = { error("Nothing stops this worker: $it") })
            val run = expected.text("run")!!
            worker.must("migrateSchema")
            worker.must("createSchema")
            storage.replayEveryRecord()

            assertEquals(expected["view"], worker.ask("view", run))
            assertEquals(expected["resumed"], JsonArray(goOn(worker, run, expected.text("errand")?.let(Errand::valueOf))))
            val story = withoutUpgrade(expected, worker.ask("story", run))
            assertEquals(sinceChanged(run, expected.getValue("story").jsonObject), sinceChanged(run, story))
            storage.replayEveryRecord()
        }
    }

    /**
     * [story] without the save that upgraded its turn to this version's format, the one thing more CHANGELOG.md says this
     * version stores of a turn it goes on with. It is the first save, and comes before a model is asked or a step started. A
     * turn whose one call only has to be read back from its step is upgraded by the save of its next model request.
     */
    private fun withoutUpgrade(expected: JsonObject, story: JsonObject): JsonObject {
        val view = expected.getValue("view").jsonObject
        val before = view.getValue("run").jsonObject
        val isOpenTurn = "kaitTurn" in before.getValue("state").jsonObject && before.text("status") != "Finished"
        if (!isOpenTurn || story.text("status") != "Finished" || expected.text("run") in READS_BACK) return story
        val events = story.getValue("events").jsonArray.toMutableList()
        val stored = view.getValue("record").jsonObject.getValue("events").jsonArray.size
        val added = events.drop(stored)
        assertEquals(emptyList(), added.takeWhile { it != SAVED }.filter { it in GOES_ON }, "a turn is upgraded before it goes on: $added")
        events.removeAt(stored + added.indexOf(SAVED))
        return JsonObject(story + ("events" to JsonArray(events)))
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

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.contentOrNull

    private companion object {
        val READS_BACK = setOf("tools-write-in-flight", "resumed-write-in-flight")
        val SAVED = JsonPrimitive("run.checkpoint")
        val GOES_ON = setOf("model.started", "attempt.started", "step.started", "child.linked").map(::JsonPrimitive)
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
