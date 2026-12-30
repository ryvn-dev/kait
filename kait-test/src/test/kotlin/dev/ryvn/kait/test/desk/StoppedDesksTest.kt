@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.WriteScenario
import dev.ryvn.kait.test.verifyWritesIn
import kotlinx.coroutines.test.runTest
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a search tells the owner of a booking desk that a stop makes answer wrongly, and that the repaired desk passes. */
class StoppedDesksTest {
    private val rule = "A stop changes nothing that a caller is told"

    private suspend fun <A> search(
        app: suspend CrashTest.Process.() -> A,
        replay: List<String> = emptyList(),
        budget: Int = 1000,
        scenario: WriteScenario<A>.() -> Unit,
    ): String {
        var report = ""
        verifyWritesIn(
            null, { clock -> InMemoryExecutionStore(clock = clock) }, app,
            replay = replay, budget = budget, print = { report += it }, replayVariable = null, scenario = scenario,
        )
        return report
    }

    private suspend fun <A> found(app: suspend CrashTest.Process.() -> A, replay: List<String> = emptyList(), scenario: WriteScenario<A>.() -> Unit): String =
        assertFailsWith<AssertionError> { search(app, replay, if (replay.isEmpty()) 1000 else 0, scenario) }.message.orEmpty()

    private fun WriteScenario<BookingDesk>.cancelAndLook() {
        call("cancel") { it.cancel("b1") }
        call("look") { it.status("b1") }
    }

    private fun assertFound(report: String, history: String) = assertEquals(
        "verifyWrites found a counterexample. Broken rule: $rule. This is a rule of Kait. Replay it with replay = listOf(\"$history\")",
        report.lines().first(),
    )

    @Test
    fun `a desk that deletes and then answers tells the guest who asks again that there is no booking`() = runTest {
        val report = found({ DeletingDesk(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "stop-after@commit#1")
        assertContains(
            report,
            "Found: The process stopped right after commit#1 (DELETE FROM bookings). After that \"cancel\" was refused to the end, 8 days later, with " +
                "NoSuchElementException: there is no booking b1. Without a stop it is told \"cancelled\".",
        )
        assertContains(report, "\nTold at last: \"cancel\" was refused with NoSuchElementException: there is no booking b1.\n")
        assertContains(report, "a status in place of a deleted row")
        assertContains(report, ". 10m, then 1h, then 1d, then 7d pass, and each time the same happens.\nSearched: ")
        assertContains(
            report,
            """
            The history, stop-after@commit#1:
              1. The caller calls "cancel".
              2. The database carries out commit#1 (DELETE FROM bookings).
              3. The process stops right after commit#1 [stop-after@commit#1].
              4. A new process starts.
              5. The caller calls "cancel" again.
              6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
              7. "cancel" throws NoSuchElementException: there is no booking b1.
            """.trimIndent(),
        )
        assertFalse("Not established" in report, report)
        assertEquals(
            report.substringBefore("Also broken, "),
            found({ DeletingDesk(stopping(kept { newDatabase() })) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }
                .substringBefore("It was replayed"),
        )
    }

    @Test
    fun `verifyWrites takes another answer for the same when the scenario says so`() = runTest {
        val app: suspend CrashTest.Process.() -> FrankDesk = { FrankDesk(stopping(kept { newDatabase() })) }
        val report = found(app) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "stop-after@commit#1")
        assertContains(report, "say so in the scenario, and the search takes them for the same: sameAnswer(\"cancel\") { _, repeat -> repeat == \"Booking b1 was already cancelled.\" }")
        val pass = search(app) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }
        }
        assertContains(pass, "verifyWrites: no counterexample found in ")
    }

    @Test
    fun `a desk that commits a claim before the work refuses the guest for ever`() = runTest {
        val report = found({ ClaimingDesk(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "stop-after@commit#1")
        assertContains(report, "with IllegalStateException: booking b1 is already being cancelled. Without a stop it is told \"cancelled\".")
        assertContains(
            report,
            "What to do: Make all changes of \"cancel\" in one transaction, with one commit. They belong to one call, and it was cut between two commits. " +
                "The work is not done. Only a part of it was committed: commit#1 (UPDATE bookings). Still missing: another UPDATE bookings. The first " +
                "part, which may be no more than a mark that the work has begun, refuses the repeat.",
        )
        assertFalse("does not know that it was done" in report, report)
    }

    @Test
    fun `a desk that remembers a confirmed change in memory forgets it at the next start`() = runTest {
        val report = found({ RememberingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertFound(report, "stop-after-answer@cancel#1")
        assertContains(report, "Found: The process stopped after it answered \"cancel\". After that \"look\" was told \"booked\". Without a stop it is told \"cancelled\".")
        assertContains(report, "  4. The process stops after it answered \"cancel\" [stop-after-answer@cancel#1].\n  5. A new process starts.")
    }

    @Test
    fun `a rule of the test finds it too when nobody asks the desk again`() = runTest {
        val report = found({ RememberingDesk(stopping(kept { newDatabase() })) }) {
            call("cancel") { it.cancel("b1") }
            invariant("a confirmed cancellation holds") { assertEquals("cancelled", it.status("b1")) }
        }
        assertContains(report.lines().first(), "Broken rule: a confirmed cancellation holds. This is your rule.")
        assertContains(report, "The history, stop-after-answer@cancel#1:")
    }

    @Test
    fun `the repaired desk passes and the first line says what was played and what was not`() = runTest {
        val report = search({ BookingDesk(stopping(kept { newDatabase() })) }) { cancelAndLook() }
        assertEquals(
            "Stopped before and after each commit (1) and after each answer (2), then started again; callers without an answer asked again. " +
                "Lost the answer of each commit (1), and each commit (1) before it arrived. Not played: a commit that the database refuses; two callers at once. " +
                "Not rebuilt by app { }: static fields, files, threads and other systems.",
            report.lines().first(),
        )
        assertContains(report, "\nverifyWrites: no counterexample found in ")
        assertContains(report, " x stop-after-answer: the process stops after a call was answered, before the next one")
        assertFalse("Not established" in report, report)
    }

    @Test
    fun `every history that is played can be played again from its text`() = runTest {
        val histories = listOf(
            "stop-before@commit#1", "stop-after@commit#1", "stop-after-answer@cancel#1", "stop-after-answer@look#1",
            "stop-before@commit#1 + stop-after@commit#2", "stop-after@commit#1 + stop-after-answer@cancel#2",
        )
        val report = search({ BookingDesk(stopping(kept { newDatabase() })) }, histories, budget = 0) { cancelAndLook() }
        assertContains(report, "verifyWrites: no counterexample in the 6 replayed histories.")
        histories.forEach { assertContains(report, "The history, $it:") }
        assertFalse("Never reached" in report, report)
    }

    // ---- What a report holds when more than one rule breaks ----

    /** Notes a request, deletes the booking, and answers: a stop between the two leaves a request, and one after them no booking. */
    private class NotingDesk(private val database: DataSource) {
        fun cancel(id: String): String {
            database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
            return DeletingDesk(database).cancel(id)
        }
    }

    @Test
    fun `a report has every rule its history breaks, and the other histories in full`() = runTest {
        val report = found({ NotingDesk(stopping(kept { newDatabase() }, rows = "SELECT id FROM requests")) }) {
            call("cancel") { it.cancel("b1") }
            invariant("a guest asks one time") { assertEquals(1, system.effects.size) }
            invariant("nothing is noted after a stop") { assertTrue(system.effects.size < 3, "${system.effects.size} requests were noted") }
        }
        assertContains(report.lines().first(), "Broken rule: One idempotency key takes effect once.")
        assertContains(report, "Replay it with replay = listOf(\"stop-after@commit#1\")")
        assertContains(report, "The same history breaks another rule:\n  - a guest asks one time. This is your rule. It broke after step ")
        assertContains(report, "Also broken, each with its shortest history:")
        assertContains(report, "Broken rule: $rule. This is a rule of Kait. Replay it with replay = listOf(\"stop-after@commit#2\")\nFound: The process stopped right after commit#2 (DELETE FROM bookings).")
        assertContains(report, "Broken rule: nothing is noted after a stop. This is your rule. Replay it with replay = listOf(\"stop-after@commit#2\")")
        assertContains(report, "The history, stop-after@commit#2:\n  1. The caller calls \"cancel\".")
    }

    // ---- The restart ----

    @Test
    fun `restart builds each process but the first`() = runTest {
        val built = mutableListOf<String>()
        search(
            { built += "app"; BookingDesk(stopping(kept { newDatabase() })) },
            listOf("stop-after@commit#1 + stop-after-answer@cancel#2"),
            budget = 0,
        ) {
            restart { built += "restart"; BookingDesk(stopping(kept<DataSource> { error("the database is there") })) }
            cancelAndLook()
        }
        assertEquals(listOf("app", "app", "app", "restart", "restart"), built, "two histories without a fault come before the replayed one")
    }

    @Test
    fun `a restart that gives back the same desk is named in the first line`() = runTest {
        class Switched(var database: DataSource) {
            fun cancel(id: String): String = BookingDesk(database).cancel(id)
        }
        lateinit var desk: Switched
        val report = search({ Switched(stopping(kept { newDatabase() })).also { desk = it } }) {
            restart { desk.also { it.database = stopping(kept { newDatabase() }) } }
            call("cancel") { it.cancel("b1") }
        }
        assertContains(report.lines().first(), "Not rebuilt by restart { }: the application itself: it gave back the same object, whose memory outlived every stop.")
    }

    @Test
    fun `a desk that goes on with the database of the stopped process is no finding`() = runTest {
        lateinit var desk: BookingDesk
        val report = found({ BookingDesk(stopping(kept { newDatabase() })).also { desk = it } }) {
            restart { desk }
            call("cancel") { it.cancel("b1") }
        }
        assertContains(report, "verifyWrites cannot search: after a stop the application still uses the database of the process that stopped, at ")
        assertContains(report, "(BookingDesk.kt:")
    }

    @Test
    fun `a service that commits while it starts is stopped there too`() = runTest {
        val app: suspend CrashTest.Process.() -> BookingDesk = {
            val database = stopping(kept { newDatabase() })
            database.connection.use { it.run("INSERT INTO bookings SELECT ?, 'booked' WHERE NOT EXISTS (SELECT 1 FROM bookings WHERE id = 'b2')", "b2") }
            BookingDesk(database)
        }
        val histories = listOf("stop-after@commit#1 + stop-after@commit#2", "stop-after@commit#2")
        val report = search(app, histories, budget = 0) { call("cancel") { it.cancel("b2") } }
        assertContains(
            report,
            """
            The history, stop-after@commit#1 + stop-after@commit#2:
              1. The database carries out commit#1 (INSERT INTO bookings).
              2. The process stops right after commit#1 [stop-after@commit#1].
              3. A new process starts.
              4. The database carries out commit#2 (INSERT INTO bookings: 0 rows).
              5. The process stops right after commit#2 [stop-after@commit#2].
              6. A new process starts.
              7. The database carries out commit#3 (INSERT INTO bookings: 0 rows).
              8. The caller calls "cancel".
            """.trimIndent(),
        )
        assertContains(
            report,
            """
            The history, stop-after@commit#2:
              1. The database carries out commit#1 (INSERT INTO bookings).
              2. The caller calls "cancel".
              3. The database carries out commit#2 (UPDATE bookings).
              4. The process stops right after commit#2 [stop-after@commit#2].
              5. A new process starts.
              6. The database carries out commit#3 (INSERT INTO bookings: 0 rows).
              7. The caller calls "cancel" again.
            """.trimIndent(),
        )
        assertContains(search(app) { call("cancel") { it.cancel("b2") } }, "no counterexample found")
    }

    @Test
    fun `a second restart block is refused`() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> {
            search({ BookingDesk(stopping(kept { newDatabase() })) }) {
                restart { BookingDesk(stopping(kept { newDatabase() })) }
                restart { BookingDesk(stopping(kept { newDatabase() })) }
            }
        }
        assertContains(refused.message.orEmpty(), "restart { } is there twice")
    }

    @Test
    fun `in atEveryPoint a stop of the store ends the connections too`() = runTest {
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = {
                stopping(kept { newDatabase() }, rows = "SELECT id FROM requests").connection.use { connection ->
                    connection.autoCommit = false
                    connection.run("INSERT INTO requests (id) VALUES (?)", "open")
                    val agent = createAgent {
                        model = FakeModel.byRound(FakeStep.reply("Noted."))
                        executionStore = store
                    }
                    try {
                        agent.start("Note it.", runId = "r1", owner = null)
                        connection.commit()
                    } finally {
                        connection.rollback()
                    }
                }
            },
            restart = { stopping(kept { newDatabase() }, rows = "SELECT id FROM requests").connection.use { it.run("INSERT INTO requests (id) VALUES (?)", "again") } },
        ) { crash -> assertEquals(listOf("again"), crash.system.effects, "${crash.point}") }
        assertTrue(points.isNotEmpty())
    }

    // ---- What it asks of the scenario ----

    @Test
    fun `an answer that differs in each run is not compared and the first line says so`() = runTest {
        class Numbered(database: DataSource) {
            private val desk = BookingDesk(database)

            fun cancel(id: String): String = "${desk.cancel(id)}, receipt ${System.nanoTime()}"
        }
        val report = search({ Numbered(stopping(kept { newDatabase() })) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report.lines().first(), "; what \"cancel\" answers, which differs from run to run.")
    }

    @Test
    fun `a desk that takes its claim back after an hour passes`() = runTest {
        class Leased(private val database: DataSource, private val now: () -> Instant) {
            fun cancel(id: String): String {
                val status = database.connection.use { it.statusOf(id) }!!
                if (status == "cancelled") return "cancelled"
                check(status == "booked" || Instant.parse(status) < now()) { "booking $id is already being cancelled" }
                set(id, "${now().plusSeconds(3600)}")
                set(id, "cancelled")
                return "cancelled"
            }

            private fun set(id: String, status: String) = database.connection.use { it.run("UPDATE bookings SET status = '$status' WHERE id = ?", id) }
        }
        val report = search({ Leased(stopping(kept { newDatabase() }), clock::instant) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "no counterexample found")
    }

    @Test
    fun `a search with nothing to stop at or nothing to count says so`() = runTest {
        val idle = found({ BookingDesk(stopping(kept { newDatabase() })) }) { call("look") { it.status("b1") } }
        assertContains(idle, "the application committed nothing through the database of stopping(...)")
        val uncounted = found({ BookingDesk(stopping(kept { newDatabase() }, rows = "SELECT id FROM requests")) }) { cancelAndLook() }
        assertContains(uncounted, "the calls added no row that the query of stopping(..., rows)")
    }
}
