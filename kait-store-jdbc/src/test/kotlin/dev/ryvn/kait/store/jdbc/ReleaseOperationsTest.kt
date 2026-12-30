@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.UpgradeDesk
import dev.ryvn.kait.released.UpgradeWorker
import dev.ryvn.kait.released.WorkerProcess
import dev.ryvn.kait.store.jdbc.NewestReleaseOperationsTest.Side.Release
import dev.ryvn.kait.store.jdbc.NewestReleaseOperationsTest.Side.ThisBuild
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A process on the newest release (`kait-released`) and one on this build work on one database for an application that has
 * child agents, stops, limits over every run, files and read steps: what one began, the other goes on with, stops, counts
 * or reads. The Upgrading part of CHANGELOG.md tells it to users.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class NewestReleaseOperationsTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var workers: Map<Side, WorkerProcess>

    /** Processes whose clocks are behind, so that the lease of a write they made is over at once. */
    private lateinit var behind: Map<Side, WorkerProcess>
    private lateinit var victims: Map<Side, Iterator<WorkerProcess>>
    private var turns = 0

    @BeforeAll
    fun startAProcessOnEachVersion() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        workers = Side.entries.associateWith { storage.process(it.classpath, it.name, mainClass = WORKER) }
        behind = Side.entries.associateWith { storage.process(it.classpath, "${it.name}-behind", behindSeconds = 3_600, mainClass = WORKER) }
        victims = Side.entries.associateWith { storage.victims(it.classpath, WORKER) }
        worker(Release).must("createSchema")
        worker(Release).must("createOutside")
        worker(ThisBuild).must("migrateSchema")
        worker(ThisBuild).must("createSchema")
    }

    @AfterEach
    fun everyRecordReplays() = storage.replayEveryRecord()

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @TestFactory
    fun aDelegatedPaymentOnePausedIsAnsweredAndEndedByTheOther() = bothWays("pauses", "answers and goes on") { pauses, goesOn ->
        val paid = Turn(Errand.DelegatedPayment)
        val asked = paid.pausedBy(pauses)
        assertEquals(asked, paid.must(goesOn, "pending").approvalIds())
        paid.must(goesOn, "resume", "approve" to asked)
        paid.assertFinished("done: done: paid a", "pay:${paid.run}:a")

        val rejected = Turn(Errand.DelegatedPayment)
        rejected.must(goesOn, "resume", "reject" to rejected.pausedBy(pauses))
        rejected.assertFinished("done: done: Error: tool call denied: approval 'ID' was denied: Too expensive.")
    }

    @TestFactory
    fun aDelegatingTurnOneWasKilledInIsEndedByTheOther() = bothWays("is killed", "goes on") { killed, goesOn ->
        for (place in listOf("saved tools", "model 2", "step ended 1", "model 3", "model 4", "conversation unsaved", "conversation saved")) {
            val turn = Turn(Errand.DelegatedNote)
            turn.killedIn(killed, place, "start")
            turn.must(goesOn, "resume")
            turn.assertFinished("done: done: noted a", "note:${turn.run}:a")
        }
    }

    @TestFactory
    fun aChildsWriteOneWasKilledInIsNotSentAgainByTheOther() = bothWays("is killed in a write", "goes on") { killed, goesOn ->
        for (found in listOf("found", null)) {
            val turn = Turn(Errand.DelegatedPayment)
            val asked = turn.pausedBy(killed)
            turn.killedIn(killed, "after a", "resume", "approve" to asked)
            val refused = turn.ask(goesOn, "resume")
            assertEquals("KAIT-E126" to "StepOutcomeUnknown", refused.text("refused") to refused.text("reason"))
            turn.must(goesOn, "reconcile", "found" to found)
            turn.must(goesOn, "resume")
            turn.assertFinished("done: done: ${found ?: "never arrived"}", "pay:${turn.run}:a")
        }
    }

    @TestFactory
    fun bothGoOnAtOnceWithWhatOnePausedAndOneOfThemWrites() = Side.entries.map { pauses ->
        DynamicTest.dynamicTest("$pauses pauses") {
            for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
                val turn = Turn(errand)
                val asked = turn.pausedBy(pauses)
                workers.values.forEach { it.send("resume", turn.run, "errand" to errand, "approve" to asked) }
                val completed = workers.values.map { it.answer() }.count { it.text("turn") == "completed" }
                assertTrue(completed <= 1, "Both versions completed ${turn.run}.")
                if (completed == 0) turn.must(ThisBuild, "resume")
                turn.assertFinished(if (errand.delegated) "done: done: paid a" else "done: paid a", "pay:${turn.run}:a")
            }
        }
    }

    @TestFactory
    fun aStopFinishesWhatTheOtherPaused() = bothWays("pauses", "stops it") { pauses, stops ->
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            val asked = turn.pausedBy(pauses)

            val stop = turn.must(stops, "stop")

            assertEquals(true to true, stop.flag("atRest") to stop.flag("seen"), "$stop")
            assertEquals(stop, turn.must(pauses, "runStop"), "both versions say the same of the stop")
            for (side in Side.entries) assertEquals("RunFinished", turn.ask(side, "resume", "approve" to asked).text("reason"))
            assertEquals(emptyList(), turn.arrivals())
        }
    }

    @TestFactory
    fun aWorkerComesToTheStopTheOtherAskedFor() = bothWays("is at work", "asks for the stop") { works, stops ->
        for (errand in listOf(Errand.Note, Errand.DelegatedNote)) for (resumable in listOf(false, true)) {
            val turn = Turn(errand, UpgradeDesk.AT_WORK)
            worker(works).send("start", turn.run, "errand" to errand)
            turn.awaitArrival()
            turn.must(stops, if (resumable) "stopResumable" else "stop")

            assertEquals("Stopped", worker(works).answer().text("turn"), "$errand, resumable = $resumable")

            val stop = turn.must(stops, "runStop")
            assertEquals(true to true, stop.flag("atRest") to stop.flag("seen"), "$stop")
            assertEquals(listOf("note:${turn.run}:a"), stop.texts("completed"))
            assertEquals(stop, turn.must(works, "runStop"), "both versions say the same of the stop")
            val resumed = turn.ask(stops, "resume")
            if (resumable) {
                assertEquals("completed", resumed.text("turn"), "$resumed")
                turn.assertFinished(if (errand.delegated) "done: done: noted a" else "done: noted a", "note:${turn.run}:a")
            } else {
                assertEquals("RunFinished", resumed.text("reason"))
                assertEquals(listOf("note:${turn.run}:a"), turn.arrivals())
            }
        }
    }

    @TestFactory
    fun aTurnOneWasKilledInComesToTheStopOfTheOtherOnceEitherGoesOn() = bothWays("is killed", "asks for the stop") { killed, stops ->
        for (goesOn in Side.entries) for (errand in listOf(Errand.Note, Errand.DelegatedNote)) {
            val turn = Turn(errand)
            turn.killedIn(killed, "saved tools", "start")
            val asked = turn.must(stops, "stop")
            assertEquals(false to false, asked.flag("atRest") to asked.flag("seen"), "$asked")

            assertEquals("Stopped", turn.must(goesOn, "resume").text("turn"), "$goesOn goes on with $errand")

            for (side in Side.entries) {
                val stop = turn.must(side, "runStop")
                assertEquals(true to true, stop.flag("atRest") to stop.flag("seen"), "$stop")
                assertEquals(1, stop.texts("notStarted").size, "$stop")
            }
            assertEquals(emptyList(), turn.arrivals())
        }
    }

    @TestFactory
    fun aStoppedTurnWithAnUnknownWriteOfOneIsFinishedByTheOtherOnceItIsReconciled() = bothWays("is killed in a write", "stops and settles") { killed, stops ->
        for (errand in listOf(Errand.Note, Errand.DelegatedNote)) {
            val turn = Turn(errand)
            turn.killedIn(killed, "after a", "start")
            val asked = turn.must(stops, "stop")
            assertEquals(false to listOf("note:${turn.run}:a"), asked.flag("atRest") to asked.texts("unknown"))
            assertEquals("StepOutcomeUnknown", turn.ask(stops, "resume").text("reason"))

            turn.must(stops, "reconcile", "found" to "found")
            assertEquals("Stopped", turn.must(stops, "resume").text("turn"))

            for (side in Side.entries) {
                val stop = turn.must(side, "runStop")
                assertEquals(true to listOf("note:${turn.run}:a"), stop.flag("atRest") to stop.texts("completed"))
                assertEquals("RunFinished", turn.ask(side, "resume").text("reason"))
            }
        }
    }

    @TestFactory
    fun aLimitCountsTheCallsOfBoth() = bothWays("writes first", "writes next") { first, next ->
        val account = "notes-of-${first.name}+"
        for (side in listOf(first, next)) Turn(Errand.Note, account).also { it.must(side, "start") }.let { it.assertFinished("done: noted a", "note:${it.run}:a") }

        for (side in listOf(first, next)) {
            val over = Turn(Errand.Note, account)
            val answer = over.must(side, "start").text("text")!!
            assertContains(answer, "tool call denied")
            assertContains(answer, "toward a limit of 2 over every run")
            assertEquals(emptyList(), over.arrivals())
            over.assertTotal("noted", used = 2, held = 0)
        }
    }

    @Test
    fun bothReachForTheLastPlaceUnderALimitAtOnceAndOneGetsIt() {
        repeat(10) { round ->
            val account = "last-place-$round+"
            Turn(Errand.Note, account).must(ThisBuild, "start")
            val turns = workers.values.associateWith { Turn(Errand.Note, account) }
            turns.forEach { (worker, turn) -> worker.send("start", turn.run, "errand" to Errand.Note) }
            val answers = turns.keys.map { it.answer().text("text") }
            assertEquals(1, answers.count { it == "done: noted a" }, "$answers")
            assertEquals(1, turns.values.sumOf { it.arrivals().size })
            turns.values.first().assertTotal("noted", used = 2, held = 0)
        }
    }

    @TestFactory
    fun aPaymentOverTheLimitThatOneAskedAboutIsMadeByTheOther() = bothWays("asks", "goes on") { asks, goesOn ->
        val account = "account-of-${asks.name}+"
        for (total in listOf(900L, 1800L)) {
            val turn = Turn(Errand.Payment, account)
            turn.must(goesOn, "resume", "approve" to turn.pausedBy(asks))
            turn.assertFinished("done: paid a", "pay:${turn.run}:a")
            turn.assertTotal("paid", used = total, held = 0)
        }
    }

    @TestFactory
    fun whatOneHoldsOfALimitIsSettledByTheOther() = bothWays("is killed in a write", "settles it") { killed, settles ->
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) for (found in listOf("found", null)) {
            val turn = Turn(errand)
            turn.killedIn(killed, "after a", "resume", "approve" to turn.pausedBy(killed))
            turn.assertTotal("paid", used = 0, held = 900)

            turn.must(settles, "reconcile", "found" to found)

            turn.assertTotal("paid", used = if (found == null) 0 else 900, held = 0)
            turn.must(settles, "resume")
            turn.assertTotal("paid", used = if (found == null) 0 else 900, held = 0)
        }
    }

    @TestFactory
    fun aFileATurnOfOneHandedOverIsReadAndDeletedByTheOther() = bothWays("saves the file", "goes on") { saves, goesOn ->
        val stays = Turn(Errand.Payment)
        val asked = stays.pausedBy(saves)
        val turn = Turn(Errand.Notes)
        turn.killedIn(saves, "step ended 2", "start")
        val file = UpgradeDesk.fileOf(turn.run)
        assertEquals(file, turn.must(goesOn, "readFile").text("file"), "while the turn is open")

        turn.must(goesOn, "resume")

        val line = "[file note.txt, text/plain, ${file.length} bytes]"
        assertContains(turn.assertFinished(null, "note:${turn.run}:a", "note:${turn.run}:b"), line)
        for (side in Side.entries) assertEquals(file, turn.must(side, "readFile").text("file"))

        worker(goesOn).must("deleteFinished")

        for (side in Side.entries) assertEquals(null, turn.must(side, "readFile").text("file"), "deleted with its run")
        stays.must(goesOn, "resume", "approve" to asked)
        stays.assertFinished("done: paid a", "pay:${stays.run}:a")
    }

    @TestFactory
    fun aReadStepOfOneIsNotTakenAgainByTheOther() = bothWays("reads", "goes on") { reads, goesOn ->
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(reads)
        assertEquals("3 of a left" to true, turn.must(reads, "readStep").let { it.text("result") to it.flag("ran") })
        assertEquals("3 of a left" to false, turn.must(goesOn, "readStep").let { it.text("result") to it.flag("ran") })
        turn.must(goesOn, "resume", "approve" to asked)
        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
    }

    @TestFactory
    fun turnsNobodyAnsweredToOneAreFinishedByTheOther() = bothWays("pauses", "finishes what expired") { pauses, finishes ->
        val open = listOf(Errand.Payment, Errand.DelegatedPayment).map { Turn(it) }
        val asked = open.map { it.pausedBy(pauses) }

        assertTrue(worker(finishes).must("finishExpired").texts("finished").containsAll(open.map { it.run }))
        for ((turn, approvals) in open.zip(asked)) {
            for (side in Side.entries) assertEquals("RunFinished", turn.ask(side, "resume", "approve" to approvals).text("reason"))
            assertEquals(emptyList(), turn.arrivals())
        }
        assertEquals(emptyList(), worker(pauses).must("finishExpired").texts("finished"), "nothing is left to finish")
    }

    @TestFactory
    fun aWriteReconciledAfterItsModelReadThatItIsUnknownIsReadAsRecordedByTheOther() = bothWays("tells its model", "goes on") { told, goesOn ->
        for (errand in listOf(Errand.Installments, Errand.DelegatedInstallments)) for (reconciles in Side.entries) for (found in listOf("found", null)) {
            val turn = Turn(errand)
            val asked = turn.toldUnknownBy(told)

            turn.must(reconciles, "reconcile", "found" to found)

            turn.must(goesOn, "resume", "approve" to asked)
            val read = "done: ${found ?: "never arrived"}; paid b; paid c"
            turn.assertFinished(if (errand.delegated) "done: $read" else read, "pay:${turn.run}:a", "pay:${turn.run}:b", "pay:${turn.run}:c")
        }
    }

    @TestFactory
    fun aTurnThatCannotEndOverAnUnknownWriteEndsWithTheOtherOnceItIsReconciled() = bothWays("tells its model", "goes on") { told, goesOn ->
        for (errand in listOf(Errand.Note, Errand.DelegatedNote)) for (found in listOf("found", null)) {
            val turn = Turn(errand, UpgradeDesk.LOST)
            val refused = behind.getValue(told).ask("start", turn.run, "errand" to errand)
            assertEquals("KAIT-E126" to "StepOutcomeUnknown", refused.text("refused") to refused.text("reason"))
            assertEquals("StepOutcomeUnknown", turn.ask(goesOn, "resume").text("reason"))

            turn.must(ThisBuild, "reconcile", "found" to found)

            turn.must(goesOn, "resume")
            val read = "done: ${found ?: "never arrived"}"
            turn.assertFinished(if (errand.delegated) "done: $read" else read, "note:${turn.run}:a")
        }
    }

    @Test
    fun aWriteOfTheReleaseReconciledBeforeAnotherStepOfItsRunIsReadAsRecordedByThisBuild() {
        val turn = Turn(Errand.Installments)
        val asked = turn.toldUnknownBy(Release)
        turn.assertReadAsRecordedAfterAnotherStep(asked, goesOn = ThisBuild)
    }

    @Test
    fun theReleaseSettlesNoTurnOfThisBuildOutsideItsLeaseAndDamagesNothing() {
        val paused = Turn(Errand.Payment)
        val asked = paused.pausedBy(ThisBuild)
        paused.assertRefusedToTheRelease("finishWithoutLease")
        paused.must(ThisBuild, "resume", "approve" to asked)
        paused.assertFinished("done: paid a", "pay:${paused.run}:a")
        val given = Turn(Errand.Payment)
        given.pausedBy(ThisBuild)
        given.must(Release, "finish")
        assertEquals("RunFinished", given.ask(ThisBuild, "resume").text("reason"), "under the lease the release finishes it")

        for (settles in Side.entries) for (found in listOf("found", null)) {
            val turn = Turn(Errand.Payment)
            turn.killedIn(ThisBuild, "after a", "resume", "approve" to turn.pausedBy(ThisBuild))
            for (what in listOf("completeWithoutLease", "failWithoutLease", "finishWithoutLease")) turn.assertRefusedToTheRelease(what)
            turn.assertTotal("paid", used = 0, held = 900)

            // The release takes the lease here because its application does; this build's calls take it themselves.
            when (settles) {
                Release -> turn.must(Release, "reconcile", "found" to found)
                ThisBuild -> turn.must(ThisBuild, if (found == null) "failWithoutLease" else "completeWithoutLease")
            }
            turn.must(settles, "resume")
            turn.assertFinished("done: ${found ?: "never arrived"}", "pay:${turn.run}:a")
        }
    }

    @Test
    fun beforeAWritesOwnLeaseIsOverTheReleaseSettlesItNeitherWayAndThisBuildOnlyAsDone() {
        val turn = Turn(Errand.Note)
        storage.process(ThisBuild.classpath, "victim-in-time", mainClass = WORKER)
            .use { it.killAt("after a", "start", turn.run, "errand" to turn.errand) }
        storage.database.endLeases()
        // The record gets the leases each try takes.
        fun stored() = turn.must(ThisBuild, "view") - "record"
        val before = stored()

        for (found in listOf("found", null)) assertEquals("StepRunning", turn.ask(Release, "reconcile", "found" to found).text("reason"))
        assertEquals("StepRunning", turn.ask(ThisBuild, "failWithoutLease").text("reason"))
        assertEquals(before, stored(), "a refused answer changes nothing but the record")

        turn.must(ThisBuild, "completeWithoutLease")
        turn.must(Release, "resume")
        turn.assertFinished("done: found", "note:${turn.run}:a")
    }

    @Test
    fun thisBuildSettlesAndFinishesTurnsOfTheReleaseWithoutBeingGivenALease() {
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            turn.pausedBy(Release)
            turn.must(ThisBuild, "finishWithoutLease")
            assertEquals("RunFinished", turn.ask(Release, "resume").text("reason"))
        }
        for (what in listOf("completeWithoutLease", "failWithoutLease")) {
            val turn = Turn(Errand.Payment)
            turn.killedIn(Release, "after a", "resume", "approve" to turn.pausedBy(Release))
            turn.must(ThisBuild, what)
            turn.must(Release, "resume")
            turn.assertFinished(if (what == "failWithoutLease") "done: never arrived" else "done: found", "pay:${turn.run}:a")
        }
    }

    @Test
    fun theReleaseLeavesNoRecordThisBuildRefusesWhereverItStops() {
        val release = storage.process(Release.classpath, UpgradeWorker.EACH_COMMIT, mainClass = WORKER)
        var commits = 0

        fun walk(turn: Turn, what: String, vararg fields: Pair<String, Any?>): JsonObject {
            release.send(what, turn.run, "errand" to turn.errand, *fields)
            while (true) {
                val answer = release.answer()
                val commit = answer["commit"] ?: return answer
                commits++
                // Its first commit may be the lease of a run that is not stored yet.
                generateSequence(turn.must(ThisBuild, "view").takeIf { it["run"] != JsonNull }) { it["child"]?.jsonObject }.forEach { view ->
                    val record = view.getValue("record").jsonObject
                    assertEquals(null, record.text("refused"), "after commit $commit of $what ${turn.errand}")
                }
                release.send("go on")
            }
        }

        for (errand in Errand.entries) {
            val turn = Turn(errand)
            val asked = walk(turn, "start")["pending"] ?: continue
            if (errand == Errand.Installments || errand == Errand.DelegatedInstallments) turn.must(ThisBuild, "reconcile", "found" to "found")
            walk(turn, "resume", "approve" to asked.jsonArray.map { it.jsonObject.text("approvalId")!! })
        }
        assertTrue(commits > 100, "$commits commits")
    }

    @Test
    fun aRecordWhoseLastEventsWereDeletedIsAShorterOneToTheReleaseAndRefusedByThisBuildWhichGoesOnWithTheTurn() {
        WorkerDatabase(dialect).use { own ->
            val sides = Side.entries.associateWith { own.process(it.classpath, it.name, mainClass = WORKER) }
            val release = sides.getValue(Release)
            val current = sides.getValue(ThisBuild)
            release.must("createSchema")
            release.must("createOutside")
            val asked = release.must("start", "cut", "errand" to Errand.Payment).approvalIds()
            val whole = release.must("view", "cut").getValue("record").jsonObject.getValue("events").jsonArray
            own.database.update(
                "DELETE FROM ${own.database.prefix}run_record_events WHERE run_id = ? AND seq = ${whole.size - 1}", "cut",
            )

            val shorter = release.must("view", "cut").getValue("record").jsonObject
            assertEquals(whole.dropLast(1), shorter.getValue("events").jsonArray.toList())
            assertEquals("KAIT-E228", current.must("view", "cut").getValue("record").jsonObject.text("refused"))

            assertEquals("completed", current.must("resume", "cut", "errand" to Errand.Payment, "approve" to asked).text("turn"))
            for (worker in sides.values) {
                assertEquals("KAIT-E228", worker.must("view", "cut").getValue("record").jsonObject.text("refused"), "a hole now")
            }
            assertEquals(listOf("pay:cut:a"), Outside(own.database).arrivals("cut"))
        }
    }

    private fun bothWays(does: String, other: String, test: (Side, Side) -> Unit): List<DynamicTest> =
        Side.entries.map { one ->
            val another = Side.entries.single { it != one }
            DynamicTest.dynamicTest("$one $does, $another $other") { test(one, another) }
        }

    /** One run of [errand], which processes of both versions work on in turn. */
    private inner class Turn(val errand: Errand, name: String = "turn") {
        val run = "$name-${++turns}"

        fun ask(side: Side, what: String, vararg fields: Pair<String, Any?>): JsonObject = worker(side).ask(what, run, "errand" to errand, *fields)

        fun must(side: Side, what: String, vararg fields: Pair<String, Any?>): JsonObject = worker(side).must(what, run, "errand" to errand, *fields)

        fun pausedBy(side: Side): List<String> = must(side, "start").approvalIds().also { assertNotEquals(emptyList(), it) }

        fun killedIn(side: Side, place: String, what: String, vararg fields: Pair<String, Any?>) {
            victims.getValue(side).next().use { it.killAt(place, what, run, "errand" to errand, *fields) }
            storage.database.endLeases()
        }

        /** Has [side] make two installments, the first of which it does not know to have arrived, and ask about the third. */
        fun toldUnknownBy(side: Side): List<String> {
            val asked = behind.getValue(side).must("start", run, "errand" to errand).approvalIds()
            val view = generateSequence(must(ThisBuild, "view")) { it["child"]?.jsonObject }.last()
            val text = if (side == Release) "outcome is unknown for intent" else "It is not known whether this was done"
            assertContains(view.getValue("run").jsonObject.getValue("state").toString(), text, message = "what its model read")
            assertEquals(listOf("pay:$run:a", "pay:$run:b"), arrivals())
            return asked
        }

        /** The first installment is reconciled, then the application takes a step in the run, and then [goesOn] goes on. */
        fun assertReadAsRecordedAfterAnotherStep(asked: List<String>, goesOn: Side) {
            must(ThisBuild, "reconcile", "found" to "found")
            assertEquals("tidied" to true, must(ThisBuild, "durableStep").let { it.text("result") to it.flag("ran") })
            must(goesOn, "resume", "approve" to asked)
            assertFinished("done: found; paid b; paid c", "pay:$run:a", "pay:$run:b", "pay:$run:c")
        }

        fun awaitArrival() {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (arrivals().isEmpty()) {
                check(System.nanoTime() < until) { "No write of $run arrived." }
                Thread.sleep(20)
            }
        }

        /** The release cannot do [what] to this turn, and all either version reads of it is as before. */
        fun assertRefusedToTheRelease(what: String) {
            val before = Side.entries.map { must(it, "view") }
            val refused = ask(Release, what)
            assertEquals("KAIT-E126" to "StaleVersion", refused.text("refused") to refused.text("reason"), what)
            assertEquals(before, Side.entries.map { must(it, "view") }, "a refused $what changes nothing")
        }

        fun assertTotal(of: String, used: Long, held: Long) {
            for (side in Side.entries) {
                val total = must(side, of)
                assertEquals(used to held, total.getValue("used").jsonPrimitive.long to total.getValue("held").jsonPrimitive.long, "used and held, to $side")
            }
        }

        fun arrivals(): List<String> = Outside(storage.database).arrivals(run)

        /** Both versions read the same of this turn: it is finished with these [writes] outside, and its answer is [text] when given. */
        fun assertFinished(text: String?, vararg writes: String): String {
            val (story, view) = Side.entries.map { must(it, "story") to must(it, "view") }.also { (one, other) -> assertEquals(one, other) }.first()
            assertEquals("Finished", story.text("status"), "$story")
            assertEquals(null, view.getValue("record").jsonObject.text("refused"))
            assertEquals(writes.toList(), arrivals())
            val answer = story.getValue("conversation").jsonArray.last().jsonObject.text("text")!!.replace(APPROVAL_ID, "ID")
            if (text != null) assertEquals(text, answer)
            return answer
        }
    }

    private fun worker(side: Side): WorkerProcess = workers.getValue(side)

    private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean

    private fun JsonObject.texts(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.approvalIds(): List<String> =
        checkNotNull(get("pending")) { "Not a paused turn: $this" }.jsonArray.map { it.jsonObject.text("approvalId")!! }

    /** Whose jars a worker process runs on. */
    enum class Side {
        Release,
        ThisBuild,
        ;

        val classpath: String
            get() = when (this) {
                Release -> File(System.getProperty("kait.released.newest.classpath")).readText()
                ThisBuild -> System.getProperty("java.class.path")
            }
    }

    private companion object {
        val WORKER: String = UpgradeWorker::class.java.name
        val APPROVAL_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

class SqliteNewestReleaseOperationsTest : NewestReleaseOperationsTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresNewestReleaseOperationsTest : NewestReleaseOperationsTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("the newest release on one database")
}
