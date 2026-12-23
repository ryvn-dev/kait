@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.released.WorkerProcess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A process killed with SIGKILL at each transaction of one tool call, and in its handler, after which two others go on
 * with the run at once. `CrashTest` and `verifyWrites` stop at the same changes in one JVM; only here do no `finally`
 * and no other thread run on, is a transaction cut off before its commit, and do two processes restart together.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class KilledWorkerTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var survivors: List<WorkerProcess>
    private lateinit var victims: Iterator<WorkerProcess>

    @BeforeAll
    fun startTheSurvivors() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        survivors = listOf("one", "other").map { storage.process(Build.Current, it) }
        victims = storage.victims(Build.Current, KillableWorker::class.java.name)
        survivors.first().must("createSchema")
        survivors.first().must("createOutside")
    }

    @AfterEach
    fun everyRecordReplays() = storage.replayEveryRecord()

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @TestFactory
    fun aWriteOfATurn(): List<DynamicTest> = Call(Errand.Note).killedAtEveryChange(firstSave = 3, lastSave = 4)

    @TestFactory
    fun aWriteAPersonApproved(): List<DynamicTest> = Call(Errand.Payment).killedAtEveryChange()

    /** The changes of both runs, without the events of their records, which the other two tests cover. */
    @TestFactory
    fun aWriteOfAChildAgent(): List<DynamicTest> = Call(Errand.DelegatedPayment).killedAtEveryChange(events = false)

    /** One [errand] with one write: how it goes when no process is killed, and when one is. */
    private inner class Call(private val errand: Errand) {
        private val output = if (errand == Errand.Note) "noted a" else "paid a"
        private val changes = mutableListOf<String>()
        private val whole: Outcome

        init {
            val run = "whole-$errand"
            val asked = pausedAsking(run)
            val watched = Worker(
                storage.database, "whole", Duration.ZERO, { error("Nothing stops this worker: $it") },
                watch = { source, _ -> storeWrites(source) { if (!it.startsWith("before")) changes += it } },
            )
            val child = childOf(run)
            watched.must(if (asked.isEmpty()) "start" else "resume", run, "errand" to errand, "approve" to asked)
            whole = Outcome(run, child)
        }

        private val started = changes.indexOfFirst { it.endsWith("StepStart") } + 1
        private val ended = changes.indexOfFirst { it.endsWith("StepEnd") } + 1

        fun killedAtEveryChange(firstSave: Int = 0, lastSave: Int = Int.MAX_VALUE, events: Boolean = true): List<DynamicTest> {
            val saves = changes.runningFold(0) { count, change -> if (change.endsWith("RunSave")) count + 1 else count }
            val window = changes.filterIndexed { at, change ->
                saves[at + 1] >= firstSave && saves[at] < lastSave && (events || !change.endsWith("RunEvent"))
            }
            val places = window.flatMap { if (it.endsWith("StepStart") || it.endsWith("StepEnd")) listOf("before $it", it) else listOf(it) }
            return (places + listOf("before a", "after a")).map { place -> DynamicTest.dynamicTest("$errand killed at $place") { killedAt(place) } }
        }

        private fun killedAt(place: String) {
            val run = "$errand-$place".replace(' ', '-')
            val asked = pausedAsking(run)
            val child = childOf(run)
            victims.next().use { it.killAt(place, if (asked.isEmpty()) "start" else "resume", run, "errand" to errand, "approve" to asked) }
            storage.database.endLeases()
            val atDeath = Outcome(run, child)
            val landed = outside.arrivals(run).isNotEmpty()
            when (place) {
                "before a" -> assertFalse(landed)
                "after a" -> assertTrue(landed)
            }

            val open = approvalIds(survivors.first().ask("pending", run, "errand" to errand))
            survivors.forEach { it.send("resume", run, "errand" to errand, "approve" to open) }
            val answers = survivors.map { it.answer() }
            val refusals = answers.mapNotNull { it.text("reason") ?: it.text("refused") }
            when (val stored = changesStoredAt(place)) {
                changes.size -> assertBothRefused("RunFinished", refusals)
                changes.size - 1 -> {
                    assertBothRefused("KAIT-E106", refusals)
                    survivors.last().must("finish", run)
                }
                in started until ended -> {
                    assertBothRefused("StepOutcomeUnknown", refusals)
                    assertEquals(atDeath.arrivals, outside.arrivals(run))
                    survivors.last().must("reconcile", run, "found" to output.takeIf { landed })
                    assertEquals("completed", survivors.last().ask("resume", run, "errand" to errand).text("turn"))
                }
                else -> assertEquals(1, refusals.size, "after change $stored: $answers")
            }

            val outcome = Outcome(run, child)
            assertEquals(if (landed || changesStoredAt(place) !in started until ended) whole.rows else whole.rowsHadTheWriteFailed(), outcome.rows)
            assertEquals(whole.told.filterKeys { isTold(it, atDeath, finishedByHand = changesStoredAt(place) == changes.size - 1) }, outcome.told)
        }

        /** Both for [why], unless one came while the other held the run's lease. */
        private fun assertBothRefused(why: String, refusals: List<String>) {
            assertEquals(2, refusals.size, "$refusals")
            assertEquals(setOf(why), refusals.toSet() - "StepRunning")
        }

        /** How many of [changes] the store holds when the process is killed at [place]. */
        private fun changesStoredAt(place: String): Int = when {
            place == "before a" || place == "after a" -> started
            place.startsWith("before ") -> place.split(' ')[1].toInt() - 1
            else -> place.split(' ')[0].toInt()
        }

        private fun pausedAsking(run: String): List<String> =
            if (errand == Errand.Note) emptyList() else approvalIds(survivors.first().must("start", run, "errand" to errand))
    }

    /**
     * What is left of [run] and its [child]: their [rows], without ids and without what a second attempt adds to the
     * record (its own events, the code of its refusal), and how often listeners were [told] how a call ended, or that a run completed.
     */
    private inner class Outcome(private val run: String, child: String?) {
        private val stories = listOfNotNull(run, child).map { survivors.first().ask("story", it) }
        private val events = stories.map { story -> story.getValue("events").jsonArray.map { it.jsonPrimitive.content } }
        val arrivals: List<String> = outside.arrivals(run)

        val rows: List<String> = stories.zip(events) { story, all ->
            val once = all.filter { it.substringBefore('.') in setOf("step", "approval") || it in TOLD_ONCE }
            val summary = JsonObject(story.getValue("summary").jsonObject - "lastCode")
            JsonObject(story - "heard" + mapOf("events" to JsonPrimitive("$once"), "summary" to summary)).toString().replace(run, "RUN")
        }
        val told: Map<Pair<Int, String>, Int> = stories.flatMapIndexed { at, story ->
            story.getValue("heard").jsonArray.map { it.jsonPrimitive.content }.filter { isEnd(it) }.map { at to it }
        }.groupingBy { it }.eachCount()

        /** Whether the run's state holds the result of a call that has no step, as a delegation's is held. */
        val holdsResult: Boolean = !(stateOf(run)?.get("results") as? JsonObject).isNullOrEmpty()

        fun startedStep(at: Int): Boolean = "step.started" in events[at]
    }

    /** The rows of a run whose write never arrived and was recorded so. */
    private fun Outcome.rowsHadTheWriteFailed(): List<String> = rows.map {
        it.replace("\"Completed\"", "\"Failed\"").replace("\"completed\"", "\"failed\"").replace("step.completed", "step.failed")
            .replace(Regex("(noted|paid) a"), "never arrived")
            .replace("\"text\":\"never arrived\",\"toolName\"", "\"text\":\"never arrived\",\"isError\":true,\"toolName\"")
            .replace(Regex("\"arrivals\":\\[[^]]*]"), "\"arrivals\":[]")
    }

    /** Whether [line] tells how a call ended, whichever worker heard it, or that a run completed: only one of two that resume it does. */
    private fun isEnd(line: String): Boolean = line.endsWith(" Completed") || !line.startsWith("model ") && !line.startsWith("end ")

    private fun stateOf(run: String): JsonObject? =
        (survivors.first().must("view", run)["run"] as? JsonObject)?.get("state") as? JsonObject

    private fun childOf(run: String): String? = (stateOf(run)?.get("link") as? JsonObject)?.text("childId")

    /**
     * Whether a listener hears [end], as one does once when no process is killed. A call whose end the store held when
     * the process died, or a person recorded, is read back and told to nobody; so is a run a person finished.
     */
    private fun isTold(end: Pair<Int, String>, atDeath: Outcome, finishedByHand: Boolean): Boolean {
        val (at, what) = end
        return end in atDeath.told || when {
            what.startsWith("end ") -> !(finishedByHand && at == 0)
            what.startsWith("desk-") -> !atDeath.holdsResult
            else -> !atDeath.startedStep(at)
        }
    }

    private val outside get() = Outside(storage.database)

    private companion object {
        val TOLD_ONCE = setOf("run.created", "child.linked", "child.returned", "run.finished")
    }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    private fun approvalIds(answer: JsonObject): List<String> =
        answer["pending"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("approvalId").jsonPrimitive.content }
}

class SqliteKilledWorkerTest : KilledWorkerTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresKilledWorkerTest : KilledWorkerTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("a process killed at each change of a call")
}
