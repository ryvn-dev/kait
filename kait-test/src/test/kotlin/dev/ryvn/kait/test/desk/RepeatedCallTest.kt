@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.CommitWork
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Keeping
import dev.ryvn.kait.test.SqlWork
import dev.ryvn.kait.test.UsedFolders
import dev.ryvn.kait.test.changedByRepeat
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.test.runTest
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a report says of a call that was cut and made again: what the repeat changed, and what to do about it, once for each cause. */
class RepeatedCallTest {
    /** Adds a night to a booking and notes the request, both in one transaction or each in its own. */
    private class NightsDesk(private val bookings: DataSource, private val requests: DataSource = bookings, private val together: Boolean = false) {
        fun addNight(booking: String, request: String): String {
            if (request !in requests.requests()) {
                if (together) {
                    bookings.transaction { connection ->
                        connection.add(booking)
                        connection.note(request)
                    }
                } else {
                    bookings.transaction { it.add(booking) }
                    requests.transaction { it.note(request) }
                }
            }
            return bookings.connection.use { it.statusOf(booking) }.orEmpty()
        }

        private fun Connection.add(booking: String) = run("UPDATE bookings SET status = status || ', one night more' WHERE id = ?", booking)

        private fun Connection.note(request: String) = run("INSERT INTO requests (id) VALUES (?)", request)
    }

    private suspend fun <A> search(app: suspend HostProcess.() -> A, replay: List<String>, scenario: EffectScenario<A>.() -> Unit): String {
        var report = ""
        val keeping = Keeping(ci = false, reason = null, folders = UsedFolders())
        verifyEffectsIn(
            app, null, replay, if (replay.isEmpty()) 1000 else 0, print = { report += it }, replayVariable = null, keeping = keeping, scenario = scenario,
        )
        return report
    }

    private suspend fun <A> found(app: suspend HostProcess.() -> A, replay: String, scenario: EffectScenario<A>.() -> Unit): List<String> =
        assertFailsWith<AssertionError> { search(app, listOf(replay), scenario) }.message.orEmpty().lines()

    private fun List<String>.toDo(): String = single { it.startsWith("What to do: ") }

    /** The line right after what the callers were told at last. */
    private fun List<String>.changed(): String = get(1 + indexOfFirst { it.startsWith("Told at last: ") })

    private fun HostProcess.database(): DataSource = stopping(kept { newDatabase() })

    private fun HostProcess.database(name: String): DataSource = stopping(kept { newDatabase() }, rows = null, name = name)

    private val oneTransaction = "Make all changes of \"add a night\" in one transaction, with one commit. They belong to one call, and it was cut between two commits: " +
        "commit#1 (UPDATE bookings) was stored, and INSERT INTO requests was not. A repeat then finds all of the work or none of it. "

    // ---- Two commits in one call ----

    @Test
    fun `a call that is cut between its two commits is told first to make them one`() = runTest {
        val app: suspend HostProcess.() -> NightsDesk = { NightsDesk(database()) }
        val nights: EffectScenario<NightsDesk>.() -> Unit = { call("add a night") { it.addNight("b1", "r1") } }

        val stopped = found(app, "stop-after@commit#1", nights)
        assertTrue(stopped.toDo().startsWith("What to do: ${oneTransaction}The row it wrote is the record: look for it before writing again"), stopped.toDo())
        assertTrue(stopped.toDo().endsWith(" If something outside the database comes between the commits, wrap it in actBlocking, so that the search sees it."), stopped.toDo())
        val lost = found(app, "lost@commit#1", nights)
        assertTrue(lost.toDo().startsWith("What to do: ${oneTransaction}A commit that fails may have been carried out all the same"), lost.toDo())

        for (report in listOf(stopped, lost)) {
            assertEquals(
                "What the repeat of \"add a night\" changed: commit#2 (UPDATE bookings: 1 row), commit#3 (INSERT INTO requests: 1 row). " +
                    "Committed before the repeat too: UPDATE bookings.",
                report.changed(),
            )
        }
        assertContains(search({ NightsDesk(database(), together = true) }, emptyList(), nights), "no counterexample found")
    }

    @Test
    fun `a rule of the test that breaks between two commits is told the same first`() = runTest {
        val report = found({ NightsDesk(database()) }, "stop-after@commit#1") {
            call("add a night") { it.addNight("b1", "r1") }
            sameAnswer("add a night") { _, _ -> true }
            invariant("one request adds one night") { desk -> assertEquals("booked, one night more", desk.addNight("b1", "r1")) }
        }
        assertContains(report.first(), "Broken rule: one request adds one night.")
        assertTrue(report.toDo().startsWith("What to do: This is a rule of your own test. ${oneTransaction}Read in the history what the fault changed."), report.toDo())
    }

    @Test
    fun `a mark before the work is told first to go into the transaction of the work`() = runTest {
        val report = found({ ClaimingDesk(database()) }, "stop-after@commit#1") { call("cancel") { it.cancel("b1") } }
        assertTrue(
            report.toDo().startsWith(
                "What to do: Make all changes of \"cancel\" in one transaction, with one commit. They belong to one call, and it was cut between two commits. " +
                    "The work is not done. Only a part of it was committed: commit#1 (UPDATE bookings). Still missing: another UPDATE bookings. The first part, " +
                    "which may be no more than a mark that the work has begun, refuses the repeat. If something outside the database comes between them, let the start",
            ),
            report.toDo(),
        )
        assertFalse("Commit both" in report.toDo(), report.toDo())
    }

    @Test
    fun `one transaction is not the first advice where it cannot hold the work`() = runTest {
        val twoDatabases = found({ NightsDesk(database("bookings"), database("requests")) }, "stop-after@commit#1") { call("add a night") { it.addNight("b1", "r1") } }
        assertTrue(twoDatabases.toDo().startsWith("What to do: What the call did was committed before its answer got out"), twoDatabases.toDo())

        val payments = Payments { _, cents, _ -> "$cents" }
        val paid = found({ ClaimingRefundDesk(database()) { order, cents, key -> system.actBlocking(key) { payments.refund(order, cents, key) } } }, "stop-after@commit#1") {
            call("refund") { it.refund("o1", 50) }
        }
        assertTrue(paid.toDo().startsWith("What to do: The work is not done. Only a part of it was committed: commit#1 (INSERT INTO requests)."), paid.toDo())
        assertContains(paid.toDo(), "refuses the repeat. Commit both in one transaction. If something outside the database comes between them, let the start")

        val once = found({ DeletingDesk(database()) }, "stop-after@commit#1") { call("cancel") { it.cancel("b1") } }
        assertFalse("in one transaction, with one commit" in once.toDo(), once.toDo())
    }

    // ---- What a repeat can go by ----

    /** Notes a visit of a guest. The call takes no id of the request, so nothing in it tells a repeat from a second visit. */
    private class VisitDesk(private val database: DataSource) {
        fun add(guest: String): String {
            database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", guest) }
            return "$guest: ${database.requests().count { it == guest }}"
        }
    }

    @Test
    fun `what a repeat can go by is said also for a call that takes no id`() = runTest {
        val visits = found({ VisitDesk(database()) }, "stop-after@commit#1") { call("add a visit") { it.add("ann") } }
        assertEquals(
            "What to do: What the call did was committed before its answer got out, and the repeat does not know that it was done. The row it wrote is the " +
                "record: look for it before writing again, by the values that each repeat sends, and answer from it. When the call takes no id of the request, " +
                "these are the values of the row itself: a unique constraint on them refuses a second row, and also a second request that is meant, so decide " +
                "whether there can be one. When that row does not show that the work was done, store that in the same transaction.",
            visits.toDo(),
        )
        val updates = found({ FrankDesk(database()) }, "stop-after@commit#1") { call("cancel") { it.cancel("b1") } }
        assertContains(updates.toDo(), "look for it before writing again, by the values that each repeat sends, and answer from it. When that row does not show")
        assertFalse("unique constraint" in updates.toDo(), "no row is added: ${updates.toDo()}")
    }

    // ---- Two rules and one cause ----

    private suspend fun <A> searched(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String =
        assertFailsWith<AssertionError> { search(app, emptyList(), scenario) }.message.orEmpty()

    private val again = "A commit that fails may have been carried out all the same"

    @Test
    fun `a lost answer that ends as the stop above did asks for no second repair`() = runTest {
        val one = "What to do: Nothing besides the repair for stop-after@commit#1 above. Both times commit#1 was carried out, its answer did not get out, and the " +
            "repeat was told the same, so the cause is one. Run the test again after it."
        for (report in listOf(
            searched({ DeletingDesk(database()) }) { call("cancel") { it.cancel("b1") } },
            searched({ NightsDesk(database()) }) { call("add a night") { it.addNight("b1", "r1") } },
            searched({ ClaimingDesk(database()) }) { call("cancel") { it.cancel("b1") } },
        )) {
            assertEquals(one, report.substringAfter("\nAlso broken, ").lines().toDo())
            assertFalse(again in report, report)
            assertContains(report, "Replay it with replay = listOf(\"lost@commit#1\")")
        }
        assertContains(found({ DeletingDesk(database()) }, "lost@commit#1") { call("cancel") { it.cancel("b1") } }.toDo(), again, message = "alone it has all of its advice")
    }

    @Test
    fun `a lost answer that ends otherwise than the stop above keeps its own advice`() = runTest {
        class BlamingDeleter(private val database: DataSource) {
            fun cancel(id: String): String = try {
                DeletingDesk(database).cancel(id)
            } catch (_: SQLException) {
                "That did not work. $id is not cancelled."
            }
        }
        class RememberingDeleter(private val database: DataSource) {
            private val failed = mutableSetOf<String>()

            fun cancel(id: String): String = try {
                DeletingDesk(database).cancel(id)
            } catch (broken: SQLException) {
                failed += id
                throw broken
            } catch (gone: NoSuchElementException) {
                if (id in failed) "$id was gone already" else throw gone
            }
        }
        for (report in listOf(
            searched({ BlamingDeleter(database()) }) { call("cancel") { it.cancel("b1") } },
            searched({ RememberingDeleter(database()) }) { call("cancel") { it.cancel("b1") } },
        )) {
            assertContains(report.lines().first(), "stop-after@commit#1")
            assertContains(report.substringAfter("\nAlso broken, ").lines()[1], "replay = listOf(\"lost@commit#1\")", message = report)
            assertTrue(report.substringAfter("\nAlso broken, ").lines().toDo().startsWith("What to do: $again"), report)
        }
    }

    @Test
    fun `a rule of the test that the same history breaks points to the finding above it`() = runTest {
        class CountedDeleter(private val database: DataSource) {
            fun cancel(id: String): String {
                database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return DeletingDesk(database).cancel(id)
            }
        }
        val report = searched({ CountedDeleter(stopping(kept { newDatabase() }, rows = "SELECT id FROM requests")) }) {
            call("cancel") { it.cancel("b1") }
            invariant("a guest asks no more than two times") { assertTrue(system.effects.size < 3, "${system.effects.size} times") }
        }
        val others = report.substringAfter("\nAlso broken, ").lines().filter { it.startsWith("What to do: ") }
        assertEquals(4, others.size, report)
        assertContains(
            report,
            "\nBroken rule: a guest asks no more than two times. This is your rule, broken in another way. Replay it with replay = listOf(\"lost@commit#2\")\n" +
                "Found: The answer to commit#2 (DELETE FROM bookings) was lost. 7 times. ",
            message = "a guest whose desk went on asks one time less, so the check says something else",
        )
        val hint = " The history is that of stop-after@commit#2 above: repair that finding first and run the test again, as this one may be gone then."
        assertFalse(hint in others.first(), others.first())
        assertTrue(others[1].startsWith("What to do: This is a rule of your own test. ") && others[1].endsWith(hint), others[1])
        assertTrue(others.last().startsWith("What to do: Nothing besides the repair for stop-after@commit#2 above. "), others.last())
    }

    // ---- One rule that breaks in more ways than one ----

    /** Pays an order back and looks at the row when the commit fails. Unless it [looksFirst] too, a request that comes again pays again. */
    private class PayingDesk(private val database: DataSource, private val looksFirst: Boolean = false) {
        fun refund(order: String): String = try {
            if (!looksFirst || order !in refunds()) database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", order) }
            "refunded"
        } catch (_: SQLException) {
            if (order in refunds()) "refunded" else "The refund did not work."
        }

        fun refunds(): List<String> = database.requests()
    }

    private val refundedOnce: EffectScenario<PayingDesk>.() -> Unit = {
        call("refund") { it.refund("o1") }
        invariant("an order is refunded once") { desk -> assertEquals(1, desk.refunds().size) }
    }

    private val lookFirst = "What to do: This is a rule of your own test. What the call did was committed before its answer got out, and the repeat does not know that " +
        "it was done. The row it wrote is the record: look for it before writing again, by the values that each repeat sends, and answer from it. When the " +
        "call takes no id of the request, these are the values of the row itself: a unique constraint on them refuses a second row, and also a second request " +
        "that is meant, so decide whether there can be one. When that row does not show that the work was done, store that in the same transaction. Read in " +
        "the history what the fault changed. Correct the application, or the rule if it may break then."

    @Test
    fun `a rule that wants exactly one row shows the refund that is missing and the one that was made twice`() = runTest {
        val report = searched({ PayingDesk(database()) }, refundedOnce)
        assertContains(
            report,
            """
            verifyEffects found a counterexample. Broken rule: an order is refunded once. This is your rule. Replay it with replay = listOf("unsent@commit#1")
            Found: The connection broke before commit#1 (INSERT INTO requests) arrived. Expected: <1> but was: <0>.
            Told at last: "refund" was told "The refund did not work.".
            What to do: This is a rule of your own test. Read in the history what the fault changed. Correct the application, or the rule if it may break then.
            """.trimIndent(),
        )
        assertContains(
            report,
            """
            The history, unsent@commit#1:
              1. The caller calls "refund".
              2. The connection breaks before commit#1 (INSERT INTO requests) arrives, which rolls it back: the application sees an SQLException, and the process goes on [unsent@commit#1].
              3. "refund" returns "The refund did not work.".
            Also broken, each with its shortest history:
            Broken rule: an order is refunded once. This is your rule, broken in another way. Replay it with replay = listOf("stop-after@commit#1")
            Found: The process stopped right after commit#1 (INSERT INTO requests). Expected: <1> but was: <2>.
            Told at last: "refund" was told "refunded".
            What the repeat of "refund" changed: commit#2 (INSERT INTO requests: 1 row). Committed before the repeat too: INSERT INTO requests.
            """.trimIndent() + "\n$lookFirst\n" +
                """
                The history, stop-after@commit#1:
                  1. The caller calls "refund".
                  2. The database carries out commit#1 (INSERT INTO requests).
                  3. The process stops right after commit#1 [stop-after@commit#1].
                  4. A new process starts.
                  5. The caller calls "refund" again.
                  6. The database carries out commit#2 (INSERT INTO requests).
                  7. "refund" returns "refunded".
                Searched: every history with one fault:
                """.trimIndent(),
        )
    }

    @Test
    fun `at most three ways of a rule are shown in full and one line names the histories of the others`() = runTest {
        val report = searched({ PayingDesk(database()) }) {
            for (order in listOf("o1", "o2", "o3")) call("refund $order") { it.refund(order) }
            invariant("each order is refunded once") { desk -> assertEquals(listOf("o1", "o2", "o3"), desk.refunds()) }
        }
        val shown = report.lines().filter { it.startsWith("The history, ") }
        assertEquals((1..3).map { "The history, unsent@commit#$it:" }, shown, report)
        assertEquals(2, report.lines().count { "Broken rule: each order is refunded once. This is your rule, broken in another way." in it }, report)
        assertContains(
            report,
            "\nThe rule \"each order is refunded once\" breaks in 3 more ways, each with another message. To read one, run it alone with KAIT_VERIFY_REPLAY: " +
                "stop-after@commit#1, stop-after@commit#2, stop-after@commit#3.\nSearched: ",
        )
    }

    @Test
    fun `a rule that says the same in each history is shown once`() = runTest {
        val report = searched({ PayingDesk(database()) }) {
            call("refund") { it.refund("o1") }
            invariant("an order is refunded once") { desk -> assertTrue(desk.refunds().size == 1, "o1 was not refunded once") }
        }
        assertContains(report, "of which 2 break a rule: ")
        assertFalse("in another way" in report || "Also broken" in report, report)
        assertEquals(1, report.lines().count { "Broken rule: an order is refunded once. This is your rule." in it }, report)
        assertEquals(1, report.lines().count { it.startsWith("Found: ") && it.endsWith(" arrived. O1 was not refunded once.") }, report)
        assertEquals(1, report.lines().count { it.startsWith("The history, ") }, report)
    }

    @Test
    fun `two runs of the same code print the same report and leave the kept files as they are`() = runTest {
        assertEquals(searched({ PayingDesk(database()) }, refundedOnce), searched({ PayingDesk(database()) }, refundedOnce))

        val dir = createTempDirectory("kept")
        fun files() = dir.walk().associate { "${dir.relativize(it)}" to it.readText() }
        searched({ PayingDesk(database()) }) { refundedOnce(); keep(dir) }
        val kept = files()
        assertContains(kept.values.single(), "\nverifyEffects  unsent@commit#1\n", message = "only the history that the report begins with is kept")
        assertContains(searched({ PayingDesk(database()) }) { refundedOnce(); keep(dir) }, "It was played first, as every kept history is; nothing else was searched.")
        assertEquals(kept, files())

        val atMostOnce: EffectScenario<PayingDesk>.() -> Unit = {
            call("refund") { it.refund("o1") }
            invariant("an order is refunded once") { desk -> assertTrue(desk.refunds().size <= 1, "${desk.refunds().size} refunds") }
            keep(dir)
        }
        assertContains(searched({ PayingDesk(database()) }, atMostOnce), "Found: The process stopped right after commit#1 (INSERT INTO requests). 2 refunds.")
        assertEquals(2, files().size, "the refund that was made twice is kept once the rule is right")

        suspend fun repaired() = search({ PayingDesk(database(), looksFirst = true) }, emptyList(), atMostOnce)
        assertContains(repaired(), "no counterexample found")
        val passed = files()
        assertContains(passed.getValue("promises.txt"), "\nrule  \"an order is refunded once\"  searched\n")
        assertContains(repaired(), "no counterexample found")
        assertEquals(passed, files())
    }

    // ---- What the repeat changed ----

    @Test
    fun `a repeat that finds nothing left to change is said to have changed no row`() = runTest {
        val deleting: suspend HostProcess.() -> DeletingDesk = { DeletingDesk(database()) }
        val refused = found(deleting, "stop-after@commit#1") { call("cancel") { it.cancel("b1") } }
        val nothing = (2..4).joinToString { "commit#$it (DELETE FROM bookings: 0 rows)" }
        assertEquals("What the 7 repeats of \"cancel\" changed: no row, as far as the statements show: $nothing and 4 more.", refused.changed())

        class NotingDesk(private val database: DataSource) {
            fun note(id: String): String {
                if (id in database.requests()) return "$id is there"
                database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return "noted"
            }
        }
        val answered = found({ NotingDesk(database()) }, "stop-after@commit#1") { call("note") { it.note("r1") } }
        assertEquals("What the repeat of \"note\" changed: no row, as nothing was committed.", answered.changed())
    }

    @Test
    fun `a report has no such line when no call was made again`() = runTest {
        val forgot = found({ RememberingDesk(database()) }, "stop-after-answer@cancel#1") {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        val answered = found({ BlamingDesk(database()) }, "lost@commit#1") { call("cancel") { it.cancel("b1") } }
        for (report in listOf(forgot, answered)) {
            assertTrue(report.changed().startsWith("What to do: "), report.changed())
            assertFalse(report.any { it.startsWith("What the ") && " changed: " in it }, report.joinToString("\n"))
        }
    }

    @Test
    fun `a call to the outside system that took effect again is said beside the rows`() = runTest {
        val report = found({ RefundDesk(database()) { _, cents, key -> system.actBlocking(key) { "$cents" } } }, "stop-after@act#1") {
            call("refund") { it.refund("o1", 50) }
        }
        assertEquals(
            "What the repeat of \"refund\" changed: commit#1 (INSERT INTO requests: 1 row). Calls to the outside system that took effect: 1.",
            report.changed(),
        )
    }

    @Test
    fun `rows that the driver did not count and rows of Kait are said to be that`() {
        fun commit(number: Int, sql: String, rows: Int?) =
            CommitWork("commit#$number", null, "pay", 2, SqlWork().apply { runs(sql); if (rows != null) ended(sql, rows) })

        fun changed(vararg commits: CommitWork) = changedByRepeat("pay", 1, commits.toList(), emptyList(), 0).substringAfter("changed: ")

        val uncounted = commit(2, "UPDATE accounts SET cents = 1", null)
        assertEquals("maybe a row: commit#2 (UPDATE accounts: rows not counted by the driver).", changed(uncounted))
        assertEquals(
            "commit#2 (UPDATE accounts: rows not counted by the driver), commit#3 (DELETE FROM holds: 2 rows).",
            changed(uncounted, commit(3, "DELETE FROM holds", 2)),
        )
        val step = commit(4, "INSERT INTO kait_steps (id) VALUES (1)", 1)
        assertEquals("no row but those that Kait keeps.", changed(step))
        assertEquals("no row, as far as the statements show: commit#5 (UPDATE accounts: 0 rows).", changed(step, commit(5, "UPDATE accounts SET cents = 1", 0)))

        fun refund(number: Int) = CommitWork(
            "commit#$number", null, "pay", number,
            SqlWork().apply { for (sql in listOf("UPDATE kait_run_leases SET until = 1", "INSERT INTO refunds VALUES (1)")) { runs(sql); ended(sql, 1) } },
        )
        val lease = commit(1, "UPDATE kait_run_leases SET until = 1", 1)
        assertFalse("Committed before" in changedByRepeat("pay", 1, listOf(refund(2)), listOf(lease), 0), "a lease of Kait that moves on is no change made twice")
        assertContains(changedByRepeat("pay", 1, listOf(refund(2)), listOf(refund(1)), 0), " Committed before the repeat too: INSERT INTO refunds.")
    }
}
