@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.Turn.Stopped as StoppedTurn
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.recoverTurns
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.manifest
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.Price
import dev.ryvn.kait.released.Stops
import dev.ryvn.kait.released.WorkerProcess
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.store.jdbc.Build.Current
import dev.ryvn.kait.store.jdbc.Build.Released
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A process on the released version and one on this build work on one database, as they do while an application is
 * upgraded one process at a time. Whoever pauses, answers, dies or goes on, every write reaches the outside once and the
 * turn ends the same. A build that is too old for what the other stored refuses and changes nothing ([Turn.does]).
 * docs/compatibility.md tells it to users.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class TwoVersionTest {

    protected abstract val dialect: JdbcDialect

    protected open fun prepareStorage() {}

    private lateinit var storage: WorkerDatabase
    private lateinit var workers: Map<Build, WorkerProcess>

    /** A process on this build whose application uses what the released version does not have. */
    private lateinit var newest: WorkerProcess
    private lateinit var victims: Map<Build, Iterator<WorkerProcess>>
    private var turns = 0

    @BeforeAll
    fun startAProcessOnEachVersion() {
        prepareStorage()
        storage = WorkerDatabase(dialect)
        workers = Build.entries.associateWith { storage.process(it, it.name.lowercase()) }
        newest = storage.process(Current, "newest", mainClass = NewestWorker::class.java.name)
        victims = Build.entries.associateWith { storage.victims(it) }
        worker(Released).must("createSchema")
        worker(Released).must("createOutside")
        worker(Current).must("migrateSchema")
        worker(Current).must("createSchema")
    }

    @AfterEach
    fun everyRecordReplays() = storage.replayEveryRecord()

    @AfterAll
    fun endTheProcesses() {
        if (::storage.isInitialized) storage.close()
    }

    @TestFactory
    fun oneBuildGoesOnWithWhatTheOtherPaused() = forEveryPair({ pauses, goesOn -> "$pauses pauses, $goesOn approves and goes on" }) { pauses, goesOn ->
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            val asked = turn.pausedBy(pauses)
            assertEquals(asked, turn.does(goesOn, "pending").approvalIds())
            turn.does(goesOn, "resume", "approve" to asked)
            turn.assertFinished(if (errand.delegated) "done: done: paid a" else "done: paid a", "pay:${turn.run}:a")
        }
    }

    @TestFactory
    fun eachApprovalIsAnsweredByEitherBuild() = Build.entries.flatMap { pauses ->
        forEveryPair({ answers, goesOn -> "$pauses pauses, $answers answers one approval, $goesOn the other" }) { answers, goesOn ->
            for (firstAnswer in listOf("approve", "reject")) {
                val turn = Turn(Errand.Payments)
                val (first, second) = turn.pausedBy(pauses)
                assertEquals(listOf(second), turn.does(answers, "decide", firstAnswer to listOf(first)).approvalIds())
                turn.does(goesOn, "resume", "approve" to listOf(second))
                val paidFirst = if (firstAnswer == "approve") "paid a" else "Error: tool call denied: approval 'ID' was denied: Too expensive."
                turn.assertFinished(
                    "done: quote a 900; paid small; $paidFirst; paid b",
                    *listOfNotNull("pay:${turn.run}:a".takeIf { firstAnswer == "approve" }, "pay:${turn.run}:b", "pay:${turn.run}:small").toTypedArray(),
                )
            }
        }
    }

    @TestFactory
    fun oneBuildRejectsWhatTheOtherPaused() = forEveryPair({ pauses, rejects -> "$pauses pauses, $rejects rejects" }) { pauses, rejects ->
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            val asked = turn.pausedBy(pauses)
            turn.does(rejects, "resume", "reject" to asked)
            val denied = "done: Error: tool call denied: approval 'ID' was denied: Too expensive."
            turn.assertFinished(if (errand.delegated) "done: $denied" else denied)
        }
    }

    @TestFactory
    fun oneBuildGoesOnWhereTheOtherWasKilled() = forBothUnlikePairs({ killed, goesOn -> "$killed is killed, $goesOn goes on" }) { killed, goesOn ->
        val places = mapOf(
            Errand.Note to listOf("saved started", "model 1", "saved tools", "step ended 1", "model 2", "conversation unsaved", "conversation saved"),
            Errand.DelegatedNote to listOf("model 2", "step ended 1", "model 3", "model 4"),
        )
        for ((errand, stops) in places) for (place in stops) {
            val turn = Turn(errand)
            turn.killedIn(killed, place, "start")
            turn.does(goesOn, "resume")
            turn.assertFinished(if (errand.delegated) "done: done: noted a" else "done: noted a", "note:${turn.run}:a")
        }
    }

    @Test
    fun aTurnTheReleasedVersionBeganIsNotRecoveredByAJobAndEndsWithAResume(): Unit = runBlocking {
        val turn = Turn(Errand.Note)
        turn.killedIn(Released, "saved tools", "start")
        val desk = Desk(store(), storage.database.conversations(storage.database.dataSource()), Outside(storage.database), "job", Stops({ null }) {})
        val before = turn.view(Current)

        for (even in listOf(false, true)) {
            val found = desk.agentFor(Errand.Note).recoverTurns(evenWithChangedAgent = even) { Desk.PRINCIPAL }.single { it.runId == turn.run }
            assertEquals("KAIT-E221", assertIs<KaitConfigurationException>(assertIs<RecoveredTurn.Refused>(found).error).code)
        }
        assertEquals(before, turn.view(Current), "a refused turn is left as it was")

        turn.does(Current, "resume")
        turn.assertFinished("done: noted a", "note:${turn.run}:a")
    }

    @TestFactory
    fun aWriteTheOtherBuildWasKilledInIsNeverSentAgain() = forEveryPair({ killed, goesOn -> "$killed is killed in a write, $goesOn goes on" }) { killed, goesOn ->
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            val asked = turn.pausedBy(killed)
            turn.killedIn(killed, "after a", "resume", "approve" to asked)
            assertEquals("StepOutcomeUnknown", turn.does(goesOn, "resume").text("reason"))
            worker(goesOn).must("reconcile", turn.run, "found" to "found")
            turn.does(goesOn, "resume")
            turn.assertFinished(if (errand.delegated) "done: done: found" else "done: found", "pay:${turn.run}:a")
        }
    }

    @Test
    fun theReleasedVersionNeverComesToAStopAndTheAnswerSaysSo() {
        for (resumable in listOf(false, true)) {
            val turn = Turn(Errand.Note)
            turn.killedIn(Released, "saved tools", "start")

            val asked = runBlocking { store().stopRun(turn.run, by = "ada", resumable = resumable) }
            assertEquals(listOf(false, false, null), listOf(asked.stopped, asked.request.seen, asked.seenAtStep))
            turn.does(Released, "resume")

            turn.assertFinished("done: noted a", "note:${turn.run}:a")
            val after = runBlocking { store().runStop(turn.run)!! }
            assertEquals(asked.request, after.request, "still not seen, though the run is over")
            assertEquals(listOf("note:${turn.run}:a"), after.completedWrites.map { it.idempotencyKey })
        }
    }

    @Test
    fun aStopFinishesATurnTheReleasedVersionPausedAndItCannotGoOn() {
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(Released)
        turn.does(Released, "decide", "approve" to asked)

        val stop = runBlocking { store().stopRun(turn.run, by = "ada") }

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals("RunFinished", worker(Released).ask("resume", turn.run, "errand" to turn.errand).text("reason"))
        assertEquals(emptyList(), turn.arrivals())
    }

    @Test
    fun aTurnTheReleasedVersionBeganComesToTheStopOnceThisBuildGoesOnWithIt() {
        val turn = Turn(Errand.Note)
        turn.killedIn(Released, "saved tools", "start")
        runBlocking { store().stopRun(turn.run, by = "ada") }

        val stop = runBlocking {
            val desk = Desk(store(), storage.database.conversations(storage.database.dataSource()), Outside(storage.database), "here", Stops({ null }) {})
            assertIs<StoppedTurn>(desk.agentFor(turn.errand).resume(turn.run, Desk.PRINCIPAL, desk.owner))
            store().runStop(turn.run)!!
        }

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(listOf("note" to false), stop.notStarted.map { it.toolName to it.handlerCalled })
        assertEquals(emptyList(), turn.arrivals())
    }

    @Test
    fun bothBuildsGoOnAtOnceAndOneOfThemWrites() {
        for (errand in listOf(Errand.Payment, Errand.DelegatedPayment)) {
            val turn = Turn(errand)
            val asked = turn.pausedBy(Released)
            workers.values.forEach { it.send("resume", turn.run, "errand" to errand, "approve" to asked) }
            val completed = workers.values.map { it.answer() }.count { it.text("turn") == "completed" }
            assertTrue(completed <= 1, "Both builds completed ${turn.run}.")
            if (completed == 0) turn.does(Current, "resume")
            turn.assertFinished(if (errand.delegated) "done: done: paid a" else "done: paid a", "pay:${turn.run}:a")
        }
    }

    @TestFactory
    fun oneBuildDeletesOnlyWhatTheOtherFinished() = forEveryPair({ works, cleansUp -> "$works works, $cleansUp cleans up" }) { works, cleansUp ->
        worker(cleansUp).must("deleteFinished")
        val finished = Turn(Errand.DelegatedNote)
        worker(works).must("start", finished.run, "errand" to finished.errand)
        val paused = Turn(Errand.Payment)
        val asked = paused.pausedBy(works)
        val childReturned = Turn(Errand.DelegatedNote)
        childReturned.killedIn(works, "model 4", "start")

        assertEquals(2, worker(cleansUp).must("deleteFinished").getValue("deleted").jsonPrimitive.int, "one run and its child's")

        assertEquals("null", finished.view(cleansUp).getValue("run").toString())
        paused.does(works, "resume", "approve" to asked)
        paused.assertFinished("done: paid a", "pay:${paused.run}:a")
        childReturned.does(works, "resume")
        childReturned.assertFinished("done: done: noted a", "note:${childReturned.run}:a")
    }

    @TestFactory
    fun aCallLimitGoesOnCountingWhereTheOtherBuildPaused() = forEveryPair({ pauses, goesOn -> "$pauses pauses, $goesOn goes on counting" }) { pauses, goesOn ->
        val turn = Turn(Errand.Capped)
        val asked = turn.pausedBy(pauses)
        assertEquals("KAIT-E102", turn.does(goesOn, "resume", "approve" to asked).text("refused"), "the third call of a turn that may make two")
        assertEquals(listOf("pay:${turn.run}:a"), turn.arrivals())
    }

    @TestFactory
    fun aTurnWhoseRunHasAReadStepKeepsItWithEitherBuild() = forEveryPair({ pauses, goesOn -> "$pauses pauses, $goesOn goes on" }) { pauses, goesOn ->
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(pauses)
        assertEquals("3 of a left", newest.must("readStep", turn.run).text("read"))
        val before = turn.view(Current)
        assertEquals("KAIT-E133", worker(goesOn).ask("scope", turn.run).text("refused"), "a durable step under the read step's id")
        assertEquals(before.getValue("run"), turn.view(Current).getValue("run"), "a refused step changes only the run's record")

        val finished = turn.does(goesOn, "resume", "approve" to asked)

        assertEquals("completed", finished.text("turn"), "as docs/compatibility.md says")
        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
        assertEquals(before.step("reserve@1"), turn.view(Current).step("reserve@1"), "the record of the read step")
    }

    @TestFactory
    fun aRunWithReadChildrenRowsIsToTheReleasedVersionARunWithReadSteps() = forEveryPair({ pauses, goesOn -> "$pauses pauses, $goesOn goes on" }) { pauses, goesOn ->
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(pauses)
        val kept = newest.must("readChildren", turn.run)
        assertEquals("x: 3 of a at x, y: 1 of a at y", kept.text("kept"))
        assertEquals(2, kept.getValue("asked").jsonPrimitive.int)
        val rows = listOf("reserve/x@1", "reserve/y@1", "reserve@1")
        val before = turn.view(Current)
        assertEquals(turn.view(Released).getValue("run"), before.getValue("run"), "the released version reads the rows this build stored")
        assertEquals("KAIT-E133", worker(goesOn).ask("scope", turn.run).text("refused"), "a durable step under the id of the kept keys")
        assertEquals(before.getValue("run"), turn.view(Current).getValue("run"), "a refused step changes only the run's record")

        val finished = turn.does(goesOn, "resume", "approve" to asked)

        assertEquals("completed", finished.text("turn"), "as docs/compatibility.md says of a read step")
        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
        for (row in rows) assertEquals(before.step(row), turn.view(Current).step(row), "the record of $row")
        val again = newest.must("readChildren", turn.run)
        assertEquals(kept.text("kept"), again.text("kept"), "a later entry of this build returns what was kept")
        assertEquals(0, again.getValue("asked").jsonPrimitive.int, "and asks no branch")
    }

    @Test
    fun aTurnStepOfThisBuildIsAStartedStepToTheReleasedVersionAndItsTurnIsClosedToIt() {
        val plan = "plan-with-a-turn"
        val waiting = newest.must("plan", plan)
        assertEquals("AwaitingApproval", waiting.text("turn"))
        val turn = waiting.text("turnRun")!!
        val before = listOf(plan, turn).map { worker(Current).must("view", it) }

        for (what in listOf("pending", "decide", "resume")) {
            val answer = worker(Released).ask(what, turn, "errand" to Errand.Payment)
            assertEquals("KAIT-E126" to "RunNotFound", answer.text("refused") to answer.text("reason"), what)
        }
        val finished = worker(Released).ask("finish", plan)
        assertEquals("KAIT-E126" to "StepOutcomeUnknown", finished.text("refused") to finished.text("reason"))
        assertEquals(before, listOf(plan, turn).map { worker(Current).must("view", it) }, "it changed nothing")

        assertEquals("Completed", newest.must("approvePlan", plan).text("turn"))
        assertEquals(listOf("pay:$plan:a"), worker(Current).ask("story", plan).getValue("arrivals").jsonArray.map { it.jsonPrimitive.content })
    }

    /**
     * The file tables and a run's files are nothing the released version knows: a process of it reads a run that has a
     * file, goes on with a turn it paused and finishes it as without them. Its own deleteFinishedRuns deletes the run and
     * leaves the file's rows.
     */
    @TestFactory
    fun theReleasedVersionDoesNotNoticeTheFileTablesOrARunsFiles() = Build.entries.map { goesOn ->
        DynamicTest.dynamicTest("$goesOn goes on") {
            val turn = Turn(Errand.Payment)
            val asked = turn.pausedBy(goesOn)
            assertEquals(true, newest.must("saveFile", turn.run).getValue("kept").jsonPrimitive.boolean)
            val before = turn.view(Current)
            assertEquals(before.getValue("run"), turn.view(Released).getValue("run"), "both builds read the same run")

            worker(goesOn).must("resume", turn.run, "errand" to turn.errand, "approve" to asked)

            turn.assertFinished("done: paid a", "pay:${turn.run}:a")
            assertEquals(true, newest.must("readFile", turn.run).getValue("kept").jsonPrimitive.boolean, "the file of the finished run")
            val stays = Turn(Errand.Payment)
            val askedOfIt = stays.pausedBy(goesOn)
            val deleted = worker(goesOn).must("deleteFinished").getValue("deleted").jsonPrimitive.int
            assertTrue(deleted >= 1, "the finished turn is old enough for the worker's deleteFinished")
            assertEquals(goesOn == Released, newest.must("readFile", turn.run).getValue("kept").jsonPrimitive.boolean, "only this build deletes the files with the run")
            stays.does(goesOn, "resume", "approve" to askedOfIt)
            stays.assertFinished("done: paid a", "pay:${stays.run}:a")
        }
    }

    @Test
    fun theReleasedVersionNeitherAnswersNorFinishesATurnPausedByARuleOverTheTurnsTotal() {
        val turn = Turn(Errand.Installments)
        val asked = newest.ask("start", turn.run, "errand" to turn.errand).approvalIds()
        assertEquals(1, asked.size, "60 and 60 are over the total, and only the second is")

        turn.assertClosedToTheReleasedVersion(asked)

        val askedAgain = newest.ask("resume", turn.run, "errand" to turn.errand, "approve" to asked).approvalIds()
        assertEquals(1, askedAgain.size, "the third payment is over the total too")
        assertEquals(listOf("pay:${turn.run}:a", "pay:${turn.run}:b"), turn.arrivals())
        newest.must("resume", turn.run, "errand" to turn.errand, "approve" to askedAgain)
        turn.assertFinished("done: paid a; paid b; paid c", "pay:${turn.run}:a", "pay:${turn.run}:b", "pay:${turn.run}:c")
    }

    @Test
    fun aRuleOverTheTurnsTotalCountsWhatTheReleasedVersionPaid() {
        val turn = Turn(Errand.Installments)
        turn.killedIn(Released, "model 2", "start")
        assertEquals(listOf("pay:${turn.run}:a", "pay:${turn.run}:b"), turn.arrivals(), "its own rule sees one call of 60 at a time")

        val asked = newest.ask("resume", turn.run, "errand" to turn.errand).approvalIds()

        assertEquals(1, asked.size, "the third payment is over the total")
        turn.assertClosedToTheReleasedVersion(asked)
        newest.must("resume", turn.run, "errand" to turn.errand, "approve" to asked)
        turn.assertFinished("done: paid a; paid b; paid c", "pay:${turn.run}:a", "pay:${turn.run}:b", "pay:${turn.run}:c")
    }

    @TestFactory
    fun aTurnThisBuildWentOnWithIsClosedToTheReleasedVersion() = listOf(Errand.Payment, Errand.DelegatedPayment).map { errand ->
        DynamicTest.dynamicTest("$errand") {
            val turn = Turn(errand)
            val asked = turn.pausedBy(Released)
            turn.killedIn(Current, "saved 1", "resume", "approve" to asked)
            assertEquals(emptyList(), turn.arrivals(), "saved before anything ran")

            turn.assertClosedToTheReleasedVersion(asked)

            turn.does(Current, "resume")
            turn.assertFinished(if (errand.delegated) "done: done: paid a" else "done: paid a", "pay:${turn.run}:a")
        }
    }

    @Test
    fun theReleasedVersionShowsItsModelTheTextOfAnOutputThisBuildCut(): Unit = runBlocking {
        val cut = Turn(Errand.Note)
        newest.must("start", cut.run, "errand" to cut.errand)
        val end = cut.view(Current).step("tool-call:0:0@0").getValue("result").jsonObject
        assertEquals(setOf("v", "outcome", "text", "next", "full"), end.keys, "the end of a call whose output was cut")
        assertEquals(setOf("length", "sha256"), end.getValue("full").jsonObject.keys, "the whole text is not in the row a run is read from")
        val text = end.text("text")!!
        assertContains(text, "[This output is not whole: the tool returned 100008 characters and only the first 80000 are shown, so its end is missing.")
        assertEquals(cut.view(Current).getValue("conversation"), cut.view(Released).getValue("conversation"), "a cut output is text")

        val turn = Turn(Errand.Payment)
        turn.killedIn(Released, "after a", "resume", "approve" to turn.pausedBy(Released))
        val stored = store().loadRun(turn.run)!!
        store().completeStep(turn.run, stored.outcomeUnknown.single().step, end, stored.run.version)

        assertEquals("completed", turn.does(Released, "resume").text("turn"))

        turn.assertFinished("done: $text", "pay:${turn.run}:a")
    }

    @Test
    fun theReleasedVersionReadsTheTextOfACallThatAlsoReturnedPartsAndArtifacts(): Unit = runBlocking {
        val run = "scope-approved-note"
        val asked = newest.must("approvedNote", run).text("approvalId")!!
        store().decideApproval(run, asked, approved = true, decidedBy = "manager-bob")
        val text = newest.must("approvedNote", run).text("text")!!
        val view = worker(Current).must("view", run)
        val end = view.step("note@1").getValue("result").jsonObject
        assertEquals(setOf("v", "outcome", "text", "parts", "artifacts"), end.keys)
        assertEquals(listOf("place", "file"), end.getValue("parts").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertEquals(run, end.getValue("parts").jsonArray.last().jsonObject.getValue("payload").jsonObject.text("run"), "the file part names its run")

        assertEquals(text, worker(Released).must("approvedNote", run).text("text"), "read back from the step")

        assertEquals(listOf("note:$run:b"), worker(Current).must("story", run).getValue("arrivals").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(view.getValue("run"), worker(Released).must("view", run).getValue("run"))
    }

    @Test
    fun aConversationWithPartsInAToolsOutputIsClosedToTheReleasedVersion(): Unit = runBlocking {
        val turn = Turn(Errand.Notes)
        newest.must("start", turn.run, "errand" to turn.errand)
        val conversations = storage.database.conversations(storage.database.dataSource())
        val said = conversations.load("conversation-${turn.run}").messages
        assertEquals(listOf(emptyList(), listOf("place", "file")), said.filterIsInstance<Message.ToolOutput>().map { output -> output.parts.map { it.type } })
        val file = said.filterIsInstance<Message.ToolOutput>().last().parts.filterIsInstance<FileContentPart>().single()
        assertEquals(turn.run, file.run, "the part names the run that holds the file")
        assertContains(said.filterIsInstance<Message.ToolOutput>().last().text, "[file note.txt, text/plain, ${file.bytes} bytes]")
        assertEquals("the note on b", JdbcFileStore(storage.database.dataSource(), storage.database.dialect, storage.database.prefix).open(turn.run, file.id)!!.use { String(it.readBytes()) })

        assertEquals("KAIT-E217", worker(Released).ask("view", turn.run).text("refused"))

        val next = Turn(Errand.Note)
        conversations.save("conversation-${next.run}", said, VersionedConversation.NO_VERSION)
        val refused = worker(Released).ask("start", next.run, "errand" to next.errand)
        assertEquals("KAIT-E217", refused.text("refused"), "$refused")
        assertEquals(emptyList(), next.arrivals(), "refused before its model was asked")
        assertEquals(said, conversations.load("conversation-${next.run}").messages, "and left as it was")
    }

    @Test
    fun theQueryOfTheUpgradePageCountsOpenTurnsByTheirFormat(): Unit = runBlocking {
        val page = File("../docs/compatibility.md").readText().substringAfter("### Open turns by format")
        val sql = Regex("```sql\n(.*?);\n```", RegexOption.DOT_MATCHES_ALL).findAll(page).map { it.groupValues[1] }.elementAt(dialect.ordinal)
        fun open(): Map<String?, Int> =
            storage.database.rows(sql.replace("kait_", storage.database.prefix)).associate { (format, turns) -> format to turns!!.toInt() }
        val before = open()

        Turn(Errand.Payment).pausedBy(Released)
        Turn(Errand.DelegatedPayment).pausedBy(Current)
        val finished = Turn(Errand.Payment)
        finished.does(Current, "resume", "approve" to finished.pausedBy(Released))
        store().saveRun("counted-without-a-turn", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)

        assertEquals(mapOf(null to 1, "5" to 1, "6" to 2), open().mapValues { (format, turns) -> turns - (before[format] ?: 0) }.filterValues { it > 0 })
    }

    @Test
    fun aSecondMigrationFillsWhatTheReleasedVersionLeftEmptyAndOneThatStartsAfterTheFirstIsRefused() {
        val turn = Turn(Errand.Payment)
        turn.does(Released, "resume", "approve" to turn.pausedBy(Released))
        fun columns() = storage.database.rows(
            "SELECT tool, idempotency_key, outcome FROM ${storage.database.prefix}steps WHERE run_id = '${turn.run}'",
        )
        assertEquals(listOf(listOf(null, null, null)), columns(), "the released version does not know the columns")
        assertEquals(emptyList(), runsThatWrote("pay:${turn.run}:a"), "so nobody finds its key")
        assertEquals(listOf("pay:${turn.run}:a" to ToolCallOutcome.Completed), turn.writes(), "and yet the step holds it")

        assertEquals("KAIT-E217", worker(Released).ask("createSchema").text("refused"))
        worker(Current).must("migrateSchema")

        assertEquals(listOf(listOf("pay", "pay:${turn.run}:a", "completed")), columns())
        assertEquals(listOf(turn.run), runsThatWrote("pay:${turn.run}:a"))
        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
    }

    @Test
    fun aWriteThisBuildStartedAndTheReleasedVersionEndedIsFoundByItsKeyAndReadAsEnded() {
        val turn = Turn(Errand.Payment)
        val key = "pay:${turn.run}:a"
        turn.killedIn(Current, "after a", "resume", "approve" to turn.pausedBy(Released))
        assertEquals(listOf(turn.run), runsThatWrote(key))
        assertEquals(listOf(key to ToolCallOutcome.Unknown), turn.writes())

        worker(Released).must("reconcile", turn.run, "found" to "found")

        val kept = "SELECT state, outcome FROM ${storage.database.prefix}steps WHERE run_id = '${turn.run}'"
        assertEquals(listOf(listOf("completed", null)), storage.database.rows(kept), "the released version leaves the outcome empty")
        assertEquals(listOf(turn.run), runsThatWrote(key))
        assertEquals(listOf(key to ToolCallOutcome.Completed), turn.writes())
        turn.does(Current, "resume")
        turn.assertFinished("done: found", key)
    }

    @Test
    fun theReleasedVersionNeverCountsTowardALimitAndWhatItPausedIsCountedByThisBuild(): Unit = runBlocking {
        val uncounted = Turn(Errand.Payment)
        uncounted.does(Released, "resume", "approve" to uncounted.pausedBy(Released))
        uncounted.assertFinished("done: paid a", "pay:${uncounted.run}:a")
        assertEquals(LimitTotal(0, 0), store().limitTotal("paid/${uncounted.run}"))

        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(Released)
        newest.must("resume", turn.run, "errand" to turn.errand, "approve" to asked)

        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
        assertEquals(LimitTotal(used = 900, held = 0), store().limitTotal("paid/${turn.run}"))
    }

    @TestFactory
    fun aHoldStaysWhenTheReleasedVersionRecordsTheEndOfTheCall() = listOf("found", null).map { found ->
        DynamicTest.dynamicTest(if (found == null) "that it failed" else "that it completed") {
            runBlocking {
                val turn = Turn(Errand.Payment)
                val asked = turn.pausedBy(Released)
                storage.process(Current, "newest victim", mainClass = NewestWorker::class.java.name)
                    .use { it.killAt("after a", "resume", turn.run, "errand" to turn.errand, "approve" to asked) }
                storage.database.endLeases()
                val key = "paid/${turn.run}"
                assertEquals(LimitTotal(used = 0, held = 900), store().limitTotal(key), "the write is unknown")

                worker(Released).must("reconcile", turn.run, "found" to found)

                assertEquals(LimitTotal(used = 0, held = 900), store().limitTotal(key), "it never counts, so the hold stays")
                newest.must("resume", turn.run, "errand" to turn.errand)
                assertEquals(LimitTotal(used = 0, held = 900), store().limitTotal(key), "and nobody settles it later")
            }
        }
    }

    @Test
    fun theReleasedVersionRefusesATurnOfALaterFormatAndChangesNothing() {
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(Released)
        fun storedFormat(from: Int, to: Int) = assertEquals(
            1,
            storage.database.update(
                "UPDATE ${storage.database.prefix}runs SET payload = REPLACE(payload, ?, ?) WHERE run_id = ?",
                "\"kaitTurn\":$from", "\"kaitTurn\":$to", turn.run,
            ),
        )
        storedFormat(Released.turnFormat, LATER)
        turn.assertClosedToTheReleasedVersion(asked)
        storedFormat(LATER, Released.turnFormat)
        turn.does(Released, "resume", "approve" to asked)
        turn.assertFinished("done: paid a", "pay:${turn.run}:a")
    }

    @Test
    fun theConfigurationOfWorkOfTheReleasedVersionIsNotRecordedAndNotGuessed() = runBlocking {
        val store = storage.store()
        val turn = Turn(Errand.Payment)
        val asked = turn.pausedBy(Released)
        assertEquals(listOf<JsonObject?>(null), store.runConfigurations(turn.run))

        worker(Current).must("resume", turn.run, "errand" to turn.errand, "approve" to asked)

        val used = store.runConfigurations(turn.run)
        assertEquals(listOf(null, "2"), used.map { it?.text("schemaVersion") })
    }

    @Test
    fun aRunThisBuildOnlyReadBackNamesNoConfigurationAndStaysReadableToTheReleasedVersion() = runBlocking {
        val run = "scope-read-back"
        worker(Released).must("scope", run)

        assertEquals("reserved a", worker(Current).must("scope", run).text("scope"))

        assertEquals(listOf<JsonObject?>(null), storage.store().runConfigurations(run))
        val current = worker(Current).must("view", run)
        val released = worker(Released).must("view", run)
        assertEquals(current - "record", released - "record")
        assertEquals(current.getValue("record").jsonObject - NUMBERS, released.getValue("record").jsonObject - NUMBERS)
    }

    @Test
    fun theReleasedVersionRefusesARecordThatNamesAConfigurationOrOfferedToolsAndReadsTheRunItself() = runBlocking {
        val store = storage.store()
        fun assertRecordRefused(run: String) {
            val before = worker(Current).must("view", run)
            val read = worker(Released).must("view", run)
            assertEquals("KAIT-E228", read.getValue("record").jsonObject.text("refused"), run)
            assertEquals(before - "record", read - "record", "the run and its steps")
            assertEquals(before, worker(Current).must("view", run), "a refused read changes nothing")
        }

        val configuration = buildJsonObject { put("schemaVersion", 2) }
        val named = buildJsonObject {
            put("v", 1)
            put("kind", "config.used")
            putJsonObject("data") { put("config", canonicalArgumentsHash(configuration).removePrefix("sha256:")) }
            putJsonObject("refs") { put("config", configuration) }
        }
        val offered = buildJsonObject {
            put("v", 1)
            put("kind", "model.started")
            putJsonObject("data") {
                put("call", UUID.randomUUID().toString())
                put("step", 0)
                putJsonArray("offered") { add("pay") }
            }
            putJsonObject("refs") {}
        }
        for ((what, event) in listOf("named" to named, "offered" to offered)) {
            val run = "scope-$what"
            worker(Released).must("scope", run)
            store.appendRunEvent(run, UUID.randomUUID().toString(), event)
            assertRecordRefused(run)
            assertEquals("reserved a", worker(Released).must("scope", run).text("scope"), "it goes on with the run all the same")
            assertRecordRefused(run)
            assertEquals(listOf("reserve:$run:a"), worker(Current).must("story", run).getValue("arrivals").jsonArray.map { it.jsonPrimitive.content })
        }

        val narrowed = createAgent {
            model = FakeModel.scripted("Nothing to look up.")
            executionStore = store
            tools { readTool<Price>("look_up", "Looks up a price") { "900" } }
            middleware { wrapModelCall { request, next -> next(request.withTools(emptyList())) } }
        }
        narrowed.start("Hello", runId = "narrowed", owner = null)
        assertRecordRefused("narrowed")
        assertEquals(listOf<JsonObject?>(narrowed.manifest()), store.runConfigurations("narrowed"))
        val started = store.runRecord("narrowed").getValue("events").jsonArray.map { it.jsonObject }.single { it.text("kind") == "model.started" }
        assertEquals("[]", started.getValue("offered").toString())
    }

    /** Without the pairs of one build with itself, for a test that starts a process at each of many places. */
    private fun forBothUnlikePairs(name: (Build, Build) -> String, test: (Build, Build) -> Unit): List<DynamicTest> =
        Build.entries.zip(Build.entries.reversed()) { one, other -> DynamicTest.dynamicTest(name(one, other)) { test(one, other) } }

    private fun forEveryPair(name: (Build, Build) -> String, test: (Build, Build) -> Unit): List<DynamicTest> =
        Build.entries.flatMap { one -> Build.entries.map { other -> DynamicTest.dynamicTest(name(one, other)) { test(one, other) } } }

    /** One run of [errand], which processes of both builds work on in turn. */
    private inner class Turn(val errand: Errand) {
        val run = "turn-${++turns}"

        fun pausedBy(build: Build): List<String> = does(build, "start").approvalIds().also {
            assertNotEquals(emptyList(), it)
            assertEquals(build.turnFormat, storedFormat(), "the format $build stores")
        }

        /**
         * Has the process on [build] do [what]. When the turn was last stored in a format later than [build] reads, it
         * must refuse with KAIT-E138 and change nothing, and the process on this build does it instead.
         */
        fun does(build: Build, what: String, vararg fields: Pair<String, Any?>): JsonObject {
            val stored = storedFormat()
            val before = view(Current)
            val answer = worker(build).ask(what, run, "errand" to errand, *fields)
            if (stored <= build.turnFormat) return answer
            assertEquals("KAIT-E138", answer.text("refused"), "$build $what of a run stored in format $stored: $answer")
            assertEquals(before, view(Current), "a refused $what changes nothing")
            return does(Current, what, *fields)
        }

        /** The released version refuses each thing it could do with this turn, which waits for a person about [asked]. */
        fun assertClosedToTheReleasedVersion(asked: List<String>) {
            val before = view(Current)
            for (what in listOf("pending", "decide", "resume")) {
                val decided = if (what == "pending") arrayOf() else arrayOf("approve" to asked)
                val answer = worker(Released).ask(what, run, "errand" to errand, *decided)
                assertEquals("KAIT-E138", answer.text("refused"), what)
            }
            assertEquals(before, view(Current), "a refused turn is left as it was")
        }

        fun killedIn(build: Build, place: String, what: String, vararg fields: Pair<String, Any?>) {
            victims.getValue(build).next().use { it.killAt(place, what, run, "errand" to errand, *fields) }
            storage.database.endLeases()
        }

        fun view(build: Build): JsonObject = worker(build).must("view", run)

        /** The key of each write the run's steps hold and how it ended, as this build reads them. */
        fun writes(): List<Pair<String?, ToolCallOutcome>> =
            runBlocking { store().loadRun(run)!!.toolWrites() }.map { it.idempotencyKey to it.outcome }

        /** The newest format the turn or its child's is stored in; 0 before it is stored. */
        private fun storedFormat(): Int = generateSequence(view(Current)) { it["child"]?.jsonObject }.maxOf { view ->
            val state = (view["run"] as? JsonObject)?.get("state") as? JsonObject
            state?.get("kaitTurn")?.jsonPrimitive?.int ?: 0
        }

        fun arrivals(): List<String> = worker(Current).ask("story", run).getValue("arrivals").jsonArray.map { it.jsonPrimitive.content }

        fun assertFinished(text: String, vararg writes: String) {
            val story = worker(Current).ask("story", run)
            assertEquals("Finished", story.text("status"), "$story")
            val said = story.getValue("conversation").jsonArray.last().jsonObject
            assertEquals(text, said.text("text")?.replace(APPROVAL_ID, "ID"))
            assertEquals(writes.toList(), arrivals())
            if (storedFormat() <= Released.turnFormat) assertReadAlike(view(Current), view(Released))
        }

        /**
         * Both builds read the same of the run and of its child's, but for a record this build wrote in: the released
         * version reads the same events from it or refuses it with KAIT-E228, and never reads something else.
         */
        private fun assertReadAlike(current: JsonObject, released: JsonObject) {
            assertEquals(current - DIFFERS, released - DIFFERS, "what each build reads of $run")
            val record = current.getValue("record").jsonObject
            val read = released.getValue("record").jsonObject
            if (record.getValue("format").jsonPrimitive.int == 1) {
                assertEquals(record, read)
            } else if (read.text("refused") != "KAIT-E228") {
                assertEquals(record - NUMBERS, read - NUMBERS, "what each build reads of the record of $run")
            }
            current["child"]?.let { assertReadAlike(it.jsonObject, released.getValue("child").jsonObject) }
        }
    }

    private fun worker(build: Build): WorkerProcess = workers.getValue(build)

    private fun store() = JdbcExecutionStore(storage.database.dataSource(), dialect, storage.database.prefix)

    private fun runsThatWrote(key: String): List<String> = runBlocking { store().listRuns(limit = 10, idempotencyKey = key) }.map { it.runId }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    private fun JsonObject.step(name: String): JsonObject =
        getValue("run").jsonObject.getValue("steps").jsonArray.map { it.jsonObject }.single { it.text("step") == name }

    private fun JsonObject.approvalIds(): List<String> =
        checkNotNull(get("pending")) { "Not a paused turn: $this" }.jsonArray.map { it.jsonObject.text("approvalId")!! }

    private companion object {
        const val LATER = 99
        val DIFFERS = setOf("record", "child")
        val NUMBERS = setOf("format", "table")
        val APPROVAL_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

class SqliteTwoVersionTest : TwoVersionTest() {
    override val dialect = JdbcDialect.Sqlite
}

class PostgresTwoVersionTest : TwoVersionTest() {
    override val dialect = JdbcDialect.PostgreSql

    override fun prepareStorage() = PostgresTestDatabase.assumeAvailable("two versions on one database")
}
