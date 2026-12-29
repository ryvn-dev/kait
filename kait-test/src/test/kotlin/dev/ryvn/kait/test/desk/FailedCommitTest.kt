@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Keeping
import dev.ryvn.kait.test.UsedFolders
import dev.ryvn.kait.test.verifyEffectsIn
import dev.ryvn.kait.test.verifyWritesIn
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** What a search finds when the connection breaks at a commit and the process goes on: the commit was carried out, or never arrived. */
class FailedCommitTest {
    private suspend fun <A> search(
        app: suspend HostProcess.() -> A,
        replay: List<String> = emptyList(),
        budget: Int = if (replay.isEmpty()) 1000 else 0,
        keyLifetime: Duration? = 24.hours,
        keeping: Keeping = Keeping(ci = false, reason = null, folders = UsedFolders()),
        scenario: EffectScenario<A>.() -> Unit,
    ): String {
        var report = ""
        verifyEffectsIn(app, keyLifetime, replay, budget, print = { report += it }, replayVariable = null, keeping = keeping, scenario = scenario)
        return report
    }

    private suspend fun <A> found(
        app: suspend HostProcess.() -> A,
        replay: List<String> = emptyList(),
        keeping: Keeping = Keeping(ci = false, reason = null, folders = UsedFolders()),
        scenario: EffectScenario<A>.() -> Unit,
    ): String = assertFailsWith<AssertionError> { search(app, replay, keeping = keeping, scenario = scenario) }.message.orEmpty()

    private val rule = "A commit that reports a failure misleads no caller"

    private fun assertFound(report: String, history: String, rule: String = this.rule) = assertEquals(
        "verifyEffects found a counterexample. Broken rule: $rule. This is a rule of Kait. Replay it with replay = listOf(\"$history\")",
        report.lines().first(),
    )

    private fun HostProcess.database(rows: String? = null): DataSource = stopping(kept { newDatabase() }, rows)

    private fun HostProcess.payments() = Payments { order, cents, key -> system.actBlocking(key) { "receipt for $cents of $order" } }

    // ---- The commit is made and its answer is lost ----

    @Test
    fun `a desk that says that it failed although the row is stored is found and one that looks again passes`() = runTest {
        val report = found({ BlamingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "lost@commit#1")
        assertContains(
            report,
            "Found: The answer to commit#1 (UPDATE bookings) was lost. After that \"cancel\" was told \"That did not work. b1 is not cancelled.\". " +
                "Without a fault it is told \"cancelled\".",
        )
        assertContains(
            report,
            "What to do: A commit that fails may have been carried out all the same, and the driver does not say which. Read your own row, or the mark that " +
                "the work was done, again on a new connection before anyone is told that it failed, and before anything is taken back or made again.\n",
        )
        assertContains(
            report,
            """
            The history, lost@commit#1:
              1. The caller calls "cancel".
              2. The database carries out commit#1 (UPDATE bookings).
              3. The answer to commit#1 is lost: the application sees an SQLException, and the process goes on [lost@commit#1].
              4. "cancel" returns "That did not work. b1 is not cancelled.".
            """.trimIndent(),
        )
        assertContains(
            report,
            "\nOnly if that answer is true although the change was stored, because it says no more than that the outcome is not known, or because the service took " +
                "the change back, say so in the scenario: sameAnswer(\"cancel\") { _, repeat -> repeat == \"That did not work. b1 is not cancelled.\" }\n",
        )
        assertContains(search({ LookingDesk(database()) }) { call("cancel") { it.cancel("b1") } }, "no counterexample found")
    }

    @Test
    fun `a desk that takes the refund back although it is noted is found and one that looks again passes`() = runTest {
        val report = found({ TakingBackDesk(database(), payments()) { "I am sorry, o1 was not refunded." } }) { call("refund") { it.refund("o1", 50) } }
        assertFound(report, "lost@commit#1")
        assertContains(report, "After that \"refund\" was told \"I am sorry, o1 was not refunded.\". Without a fault it is told \"refunded\".")
        assertContains(report, "before anything is taken back or made again.")
        assertFalse("say so in the scenario" in report, "one refund more took effect than without a fault: $report")

        // A guest who gets an exception asks again and is told that all is well. Only a rule about the money sees that it is not.
        val scenario: EffectScenario<TakingBackDesk>.() -> Unit = {
            call("refund") { it.refund("o1", 50) }
            invariant("a refund that is noted is not taken back") { desk ->
                if (desk.isNoted("o1")) assertFalse("take back o1" in system.effects, "it is noted, and was taken back")
            }
        }
        val refusing = found({ TakingBackDesk(database(), payments()) { throw IllegalStateException("not refunded", it) } }, listOf("lost@commit#1"), scenario = scenario)
        assertContains(refusing.lines().first(), "Broken rule: a refund that is noted is not taken back. This is your rule. Replay it with replay = listOf(\"lost@commit#1\")")

        val looking = search({ TakingBackDesk(database(), payments(), looksAgain = true) { "I am sorry, o1 was not refunded." } }) { call("refund") { it.refund("o1", 50) } }
        assertContains(looking, "no counterexample found")
    }

    @Test
    fun `a second row after a commit that failed is found when the rows are counted`() = runTest {
        val report = found({ RememberingDesk(database("SELECT id FROM requests")) }, listOf("lost@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "lost@commit#1", "One idempotency key takes effect once")
        assertContains(report, "Found: The answer to commit#1 (INSERT INTO requests) was lost. A row with key \"b1\" was committed 2 times.")
        assertContains(report, "What to do: A commit that fails may have been carried out all the same")
        assertContains(report, "transactionStep of kait-store-jdbc")
    }

    @Test
    fun `a repeat that does not know that it was done is found after a lost answer as after a stop`() = runTest {
        val report = found({ DeletingDesk(database()) }, listOf("lost@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertFound(report, "lost@commit#1")
        assertContains(report, "After that \"cancel\" was refused to the end, 8 days later, with NoSuchElementException: there is no booking b1. Without a fault it is told")
        assertContains(report, "and the repeat does not know that it was done. Store what was done where the repeat finds it")
        assertContains(report, "  4. \"cancel\" throws SQLException: The connection to the database broke during the commit.\n  5. The caller calls \"cancel\" again.\n")

        val marked = found({ ClaimingDesk(database()) }, listOf("lost@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertFound(marked, "lost@commit#1")
        assertContains(marked, "The work is not done. Only a part of it was committed: commit#1 (UPDATE bookings). Still missing: another UPDATE bookings.")
        assertContains(marked, "a stop cuts off the catch block that would, and a broken connection stops it from doing so.")
    }

    @Test
    fun `an answer that is as true is accepted after a lost answer too`() = runTest {
        val report = search({ FrankDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }
        }
        assertContains(report, " of them a caller was told something else than without a fault, which sameAnswer of the scenario accepts: \"cancel\".")
    }

    // ---- The commit does not arrive ----

    @Test
    fun `a commit that did not arrive is played and an answer that says so is no finding`() = runTest {
        val played = search({ LookingDesk(database()) }, listOf("unsent@commit#1")) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertContains(
            played,
            """
            The history, unsent@commit#1:
              1. The caller calls "cancel".
              2. The connection breaks before commit#1 (UPDATE bookings) arrives, which rolls it back: the application sees an SQLException, and the process goes on [unsent@commit#1].
              3. "cancel" returns "That did not work. b1 is not cancelled.".
              4. The caller calls "look", which returns "booked".
            """.trimIndent(),
        )
        assertContains(search({ BookingDesk(database()) }, listOf("unsent@commit#1")) { call("cancel") { it.cancel("b1") } }, "  5. The database carries out commit#2 (UPDATE bookings).")
    }

    @Test
    fun `a desk that hides the failure is found by the call that looks and named in a pass without one`() = runTest {
        val report = found({ HidingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertFound(report, "unsent@commit#1")
        assertContains(report, "Found: The connection broke before commit#1 (UPDATE bookings) arrived. After that \"look\" was told \"booked\". Without a fault it is told \"cancelled\".")
        assertContains(report, "What to do: A call answered as if all was done, although its commit had failed and never arrived. Still missing: UPDATE bookings.")
        assertFalse("say so in the scenario" in report, report)

        val pass = search({ HidingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertContains(pass, " of them a call answered as usual although a commit of it had failed and never arrived, and no later call was told otherwise.")
        assertContains(pass, "To read one, run it alone with KAIT_VERIFY_REPLAY: unsent@commit#1.")
        assertFalse("answered as usual" in search({ LookingDesk(database()) }) { call("cancel") { it.cancel("b1") } })
    }

    @Test
    fun `a desk that keeps one connection for ever never works again and is told so`() = runTest {
        class OneConnection(database: DataSource) {
            private val connection = database.connection

            fun cancel(id: String): String {
                if (connection.statusOf(id) != "cancelled") connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id)
                return "cancelled"
            }
        }
        for (history in listOf("lost@commit#1", "unsent@commit#1")) {
            val report = found({ OneConnection(database()) }, listOf(history)) { call("cancel") { it.cancel("b1") } }
            assertFound(report, history)
            assertContains(report, "was refused to the end, 8 days later, with SQLException: This connection is closed.")
            assertContains(report, "The service goes on with the connection that broke.")
        }
    }

    @Test
    fun `a payment is made twice when the note of it did not arrive and the provider drops no key`() = runTest {
        val report = assertFailsWith<AssertionError> {
            search({ RefundDesk(database(), payments()) }, listOf("unsent@commit#1"), keyLifetime = null) { call("refund") { it.refund("o1", 50) } }
        }.message.orEmpty()
        assertFound(report, "unsent@commit#1", "One idempotency key takes effect once")
        assertContains(report, "The connection broke before commit#1 (INSERT INTO requests) arrived. Key \"refund o1\" took effect 2 times")
    }

    @Test
    fun `what others are told while a call is refused so far is not compared`() = runTest {
        val report = search({ BookingDesk(database()) }, listOf("unsent@commit#1 + unsent@commit#2")) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertContains(report, "The caller calls \"look\", which returns \"booked\".")
        assertContains(report, "\"cancel\" returns \"cancelled\".")
    }

    /** The commit is stored, and the connection breaks again when the desk looks: nobody can know then, and it says so. */
    @Test
    fun `a desk that lost its connection again when it looked may say that it does not know`() = runTest {
        class CarefulDesk(private val database: DataSource) {
            fun cancel(id: String): String = try {
                BookingDesk(database).cancel(id)
            } catch (_: SQLException) {
                try {
                    database.transaction { "${it.statusOf(id)}" }
                } catch (_: SQLException) {
                    "I do not know whether $id is cancelled."
                }
            }
        }
        val report = search({ CarefulDesk(database()) }, listOf("lost@commit#1 + unsent@commit#2")) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "\"cancel\" returns \"I do not know whether b1 is cancelled.\".")
    }

    // ---- At a start, and in recover ----

    @Test
    fun `a service whose commit fails while it starts is started again`() = runTest {
        val app: suspend HostProcess.() -> BookingDesk = {
            val database = database()
            database.connection.use { it.run("INSERT INTO bookings SELECT ?, 'booked' WHERE NOT EXISTS (SELECT 1 FROM bookings WHERE id = 'b2')", "b2") }
            BookingDesk(database)
        }
        val report = search(app, listOf("lost@commit#1", "unsent@commit#1")) { call("cancel") { it.cancel("b2") } }
        assertContains(
            report,
            """
              2. The answer to commit#1 is lost: the application sees an SQLException, and the process goes on [lost@commit#1].
              3. The application does not start on a broken connection, and its process ends.
              4. A new process starts.
            """.trimIndent().prependIndent("  "),
        )
        assertContains(search(app) { call("cancel") { it.cancel("b2") } }, "no counterexample found")
    }

    @Test
    fun `what callers are told before recover has run again is not compared`() = runTest {
        class Queue(private val database: DataSource) {
            fun ask(id: String): String {
                database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return "we will cancel $id"
            }

            fun work() = database.requests().distinct().forEach { BookingDesk(database).cancel(it) }
        }
        val report = search({ Queue(database()) }) {
            call("ask") { it.ask("b1") }
            recover { it.work() }
            invariant("the booking is cancelled in the end") { queue -> queue.work(); assertEquals("we will cancel b2", queue.ask("b2")) }
        }
        assertContains(report, "no counterexample found")
    }

    // ---- What a commit is, and how many histories there are ----

    @Test
    fun `a commit that changes nothing has no answer to lose`() = runTest {
        class Reading(private val database: DataSource) {
            fun cancel(id: String): String = BookingDesk(database).cancel(id)

            fun status(id: String): String = try {
                database.transaction { it.statusOf(id) } ?: "unknown"
            } catch (_: SQLException) {
                "ask again later"
            }
        }
        val report = search({ Reading(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertContains(report.lines().first(), "Lost the answer of each writing commit (1), and each commit (2) before it arrived. Not played: ")
        assertContains(report, "  9 of 9 with one fault")
    }

    @Test
    fun `a budget that does not hold all holds the stops first`() = runTest {
        val report = search({ RefundDesk(database(), payments()) }, budget = 14) {
            call("refund") { it.refund("o1", 50) }
            call("another") { it.refund("o2", 50) }
        }
        val first = report.lines().first()
        assertContains(first, "Stopped before and after each commit (2) and each wrapped call (2), and after each answer (2)")
        assertContains(first, "Lost the answer of 1 of 2 commits and each wrapped call (2), and 1 of 2 commits before it arrived.")
        assertContains(report, "\n  14 of 16 with one fault")
    }

    // ---- Kept files, replay, and the other search ----

    @Test
    fun `a kept file of a search without these faults is read and holds and says what is new`(@TempDir dir: Path) = runTest {
        dir.resolve("histories").createDirectories().resolve("43e76b14.txt").writeText("verifyEffects  stop-after@commit#1\n")
        val old = """
            # The promises of this application.
            kait-promises 2
            fault  stop-after  searched
            fault  stop-after-answer  searched
            fault  stop-before  searched
            history  43e76b14  kept
            rule  "A stop changes nothing that a caller is told"  searched
            rule  "One idempotency key takes effect once"  searched
            rule  "The same business write is not made under two keys"  searched
        """.trimIndent() + "\n"
        val promises = dir.resolve("promises.txt").also { it.writeText(old) }
        val scenario: EffectScenario<BookingDesk>.() -> Unit = {
            call("cancel") { it.cancel("b1") }
            keep(dir)
        }
        val report = search({ BookingDesk(database()) }, scenario = scenario)
        assertContains(report, "hold: none changed. Not in the file yet: fault  lost, fault  unsent, rule  \"$rule\". To add them, run ")
        assertEquals(old, promises.readText())
        search({ BookingDesk(database()) }, keeping = Keeping(ci = false, reason = "yes", folders = UsedFolders()), scenario = scenario)
        assertContains(promises.readText(), "fault  unsent  searched\n")

        assertContains(found({ BlamingDesk(database()) }) { call("cancel") { it.cancel("b1") }; keep(dir) }.lines().first(), "Its history is in $dir")
        assertEquals(listOf("stop-after@commit#1", "lost@commit#1").toSet(), dir.resolve("histories").listDirectoryEntries().map { file ->
            file.readText().lines().first { it.startsWith("verifyEffects") }.substringAfter("  ")
        }.toSet())
    }

    @Test
    fun `a commit that never arrives is played and a call that never arrives is refused by name`() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> { search({ RefundDesk(database(), payments()) }, listOf("unsent@act#1")) { call("refund") { it.refund("o1", 50) } } }
        assertEquals(
            "verifyEffects cannot replay \"unsent@act#1\": it does not play unsent at act. It plays stop-before, stop-after, stop-after-answer, lost, and unsent " +
                "at a commit; verifyWrites plays the rest.",
            refused.message,
        )
    }

    @Test
    fun `verifyWrites plays the same at a commit through stopping`() = runTest {
        suspend fun <A> report(app: suspend HostProcess.() -> A, call: (A) -> Any?): String {
            var report = ""
            verifyWritesIn(
                null, { clock -> InMemoryExecutionStore(clock = clock) }, { app() }, print = { report += it }, replayVariable = null,
            ) { call("cancel") { call(it) } }
            return report
        }
        val failure = assertFailsWith<AssertionError> { report({ BlamingDesk(database()) }) { it.cancel("b1") } }.message.orEmpty()
        assertContains(failure.lines().first(), "Broken rule: $rule. This is a rule of Kait. Replay it with replay = listOf(\"lost@commit#1\")")
        assertContains(report({ LookingDesk(database()) }) { it.cancel("b1") }, "no counterexample found")
    }
}
