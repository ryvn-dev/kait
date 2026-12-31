@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Keeping
import dev.ryvn.kait.test.UsedFolders
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a run says when more than one kept or replayed history has something to say. */
class SeveralKeptHistoriesTest {
    @TempDir
    lateinit var folder: Path

    /** Pays an order back each time it is asked, and tells the guest that it failed whenever the database throws. */
    private class HastyDesk(private val database: DataSource) {
        fun refund(order: String): String = try {
            database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", order) }
            "refunded"
        } catch (_: SQLException) {
            "The refund did not work."
        }

        fun refunds(): List<String> = database.requests()
    }

    private val atMostOnce: EffectScenario<HastyDesk>.() -> Unit = {
        call("refund") { it.refund("o1") }
        invariant("an order is refunded at most once") { desk -> assertTrue(desk.refunds().size <= 1, "${desk.refunds().size} refunds") }
    }

    private fun kept(name: String, history: String): Path =
        folder.resolve("histories").createDirectories().resolve("$name.txt").also { it.writeText("verifyEffects  $history\n") }

    private fun HostProcess.database(): DataSource = stopping(kept { newDatabase() })

    private suspend fun <A> report(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String = report(app, emptyList(), null, scenario)

    /** The report with [replay] in the test and [variable] in the environment, and with the kept files unless [keep] is false. */
    private suspend fun <A> report(
        app: suspend HostProcess.() -> A,
        replay: List<String>,
        variable: String?,
        scenario: EffectScenario<A>.() -> Unit,
        keep: Boolean = true,
    ): String = assertFailsWith<AssertionError> {
        verifyEffectsIn(app, replay = replay, print = {}, replayVariable = variable, keeping = Keeping(ci = false, reason = null, folders = UsedFolders())) {
            scenario()
            if (keep) keep(folder)
        }
    }.message.orEmpty()

    /** How often the desk was built: once for each process, so twice for a history with a stop. Two histories without a fault come first. */
    private var built = 0

    private fun HostProcess.hasty(): HastyDesk = HastyDesk(database()).also { built++ }

    /** The report of the desk that refunds twice, with [histories] in `replay`. */
    private suspend fun replayed(vararg histories: String): String = report({ hasty() }, histories.toList(), null, atMostOnce, keep = false)

    /** The same with [histories] in the environment variable. */
    private suspend fun named(vararg histories: String): String =
        report({ hasty() }, emptyList(), histories.joinToString(", "), atMostOnce, keep = false)

    /** What the search of a desk that is right prints, with [replay] in the test and [variable] in the environment, and with the kept files. */
    private suspend fun pass(replay: List<String>, variable: String?): String {
        var printed = ""
        val keeping = Keeping(ci = false, reason = null, folders = UsedFolders())
        verifyEffectsIn({ BookingDesk(database()) }, replay = replay, print = { printed += it }, replayVariable = variable, keeping = keeping) {
            call("cancel") { it.cancel("b1") }
            keep(folder)
        }
        return printed
    }

    @Test
    fun `each kept history that breaks a rule is named with the rule, its file and the command that runs it alone`() = runTest {
        val twice = kept("a", "stop-after@commit#1")
        val lost = kept("b", "lost@commit#1")
        kept("c", "unsent@commit#1")

        val report = report({ HastyDesk(database()) }, atMostOnce)

        assertEquals(
            "verifyEffects found a counterexample. Broken rule: an order is refunded at most once. This is your rule. Its history is in $twice",
            report.lines().first(),
        )
        assertContains(
            report,
            """
              7. "refund" returns "refunded".
            Also broken, each in a kept history of its own:
            Broken rule: A commit that reports a failure misleads no caller. This is a rule of Kait. Its history is in $lost
            Found: The answer to commit#1 (INSERT INTO requests) was lost. After that "refund" was told "The refund did not work.". Without a fault it is told "refunded".
            Told at last: "refund" was told "The refund did not work.".
            What to do: A commit that fails may have been carried out all the same, and the driver does not say which.
            """.trimIndent(),
        )
        val second = report.substringAfter("\nAlso broken, ")
        assertContains(second, "\nTo run it alone, change no code: KAIT_VERIFY_REPLAY=\"lost@commit#1\" ")
        assertContains(
            second,
            """
            The history, lost@commit#1:
              1. The caller calls "refund".
              2. The database carries out commit#1 (INSERT INTO requests).
              3. The answer to commit#1 is lost: the application sees an SQLException, and the process goes on [lost@commit#1].
              4. "refund" returns "The refund did not work.".
            Only if that answer is true
            """.trimIndent(),
        )
        assertContains(second, "\nPlayed first: 3 kept histories, of which 2 break a rule. Nothing else was searched.\nNot searched:\n")
    }

    @Test
    fun `one that breaks a rule alone leaves the report as it is with one kept history`() = runTest {
        kept("a", "stop-after@commit#1")
        val alone = report({ HastyDesk(database()) }, atMostOnce)
        kept("b", "unsent@commit#1")

        assertEquals(alone, report({ HastyDesk(database()) }, atMostOnce))
        assertContains(alone, "\nIt was played first, as every kept history is; nothing else was searched.\n")
        assertFalse("Also broken" in alone, alone)
    }

    /** The end of each report that is here in full. */
    private val notSearched =
        "Not searched:\n" +
            "  - three faults or more in one history\n" +
            "  - a real kill of the process: here finally blocks still run\n" +
            "  - two processes, or two calls, at the same time\n" +
            "  - a commit that does not go through stopping(...), and a stop in the middle of a batch in auto-commit mode\n" +
            "  - a commit that the database refuses, and a database that is still away after a connection to it broke\n" +
            "  - a write that leaves the database and is in no actBlocking(...)\n" +
            "  - an outside call that never arrives, is never answered or takes effect late, an outside system that has forgotten a key, and a " +
            "caller who has an answer and asks again"

    @Test
    fun `the report of one kept history that breaks a rule reads like this`() = runTest {
        val twice = kept("a", "stop-after@commit#1")
        assertEquals(
            "verifyEffects found a counterexample. Broken rule: an order is refunded at most once. This is your rule. Its history is in FILE\n" +
                "Found: The process stopped right after commit#1 (INSERT INTO requests). 2 refunds.\n" +
                "Told at last: \"refund\" was told \"refunded\".\n" +
                "What the repeat of \"refund\" changed: commit#2 (INSERT INTO requests: 1 row). Committed before the repeat too: INSERT INTO requests.\n" +
                "What to do: This is a rule of your own test. What the call did was committed before its answer got out, and the repeat does not " +
                "know that it was done. The row it wrote is the record: look for it before writing again, by the values that each repeat sends, and " +
                "answer from it. When the call takes no id of the request, these are the values of the row itself: a unique constraint on them " +
                "refuses a second row, and also a second request that is meant, so decide whether there can be one. When that row does not show that " +
                "the work was done, store that in the same transaction. Read in the history what the fault changed. Correct the application, or the " +
                "rule if it may break then.\n" +
                "It is kept as FILE.\n" +
                "To run it alone, change no code: KAIT_VERIFY_REPLAY=\"stop-after@commit#1\" ./gradlew -p kait-test test --rerun --tests " +
                "\"SeveralKeptHistoriesTest.the report of one kept history that breaks a rule reads like this\"\n" +
                "The history, stop-after@commit#1:\n" +
                "  1. The caller calls \"refund\".\n" +
                "  2. The database carries out commit#1 (INSERT INTO requests).\n" +
                "  3. The process stops right after commit#1 [stop-after@commit#1].\n" +
                "  4. A new process starts.\n" +
                "  5. The caller calls \"refund\" again.\n" +
                "  6. The database carries out commit#2 (INSERT INTO requests).\n" +
                "  7. \"refund\" returns \"refunded\".\n" +
                "It was played first, as every kept history is; nothing else was searched.\n" +
                notSearched,
            report({ HastyDesk(database()) }, atMostOnce).replace("$twice", "FILE"),
        )
    }

    /** A database whose connections define a table before the service gets them, as those of a framework do. */
    private class Defining(private val source: DataSource) : DataSource by source {
        override fun getConnection(): Connection = source.connection.also { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS vectors (id TEXT)") }
        }
    }

    @Test
    fun `what only a kept history that breaks no rule has to say stays out of the report of one that breaks one`() = runTest {
        /** The report when the connections of the processes [defining] set themselves up. */
        suspend fun report(vararg defining: Int): String {
            built = 0
            return report({ HastyDesk(database().let { if (++built in defining) Defining(it) else it }) }, atMostOnce)
        }
        val lost = kept("b", "lost@commit#1")
        val alone = report()
        val before = kept("a", "stop-before@commit#1")
        assertEquals(alone, report(3, 4), "played before it")
        before.deleteExisting()
        kept("c", "stop-before@commit#1")
        assertEquals(alone, report(4, 5), "played after it")

        lost.deleteExisting()
        assertContains(report(3, 4), "\n  - a fault while a new connection sets itself up as the ones before it did", message = "the passing history says it")
    }

    private val cancelled: EffectScenario<DeletingDesk>.() -> Unit = { call("cancel") { it.cancel("b1") } }

    @Test
    fun `a lost answer below a stop with the same cause asks for no second repair, and a stop below a lost answer has its own`() = runTest {
        kept("a", "stop-after@commit#1")
        val lost = kept("b", "lost@commit#1")
        val below = report({ DeletingDesk(database()) }, cancelled).substringAfter("\nAlso broken, ")
        assertContains(below, "Its history is in $lost\n")
        assertContains(below, "\nWhat to do: Nothing besides the repair for stop-after@commit#1 above. Both times commit#1 was carried out")

        kept("a", "lost@commit#1")
        val stop = kept("b", "stop-after@commit#1")
        val own = report({ DeletingDesk(database()) }, cancelled).substringAfter("\nAlso broken, ")
        assertContains(own, "Its history is in $stop\n")
        assertContains(own, "\nWhat to do: What the call did was committed before its answer got out")
    }

    @Test
    fun `at most three histories of one rule are shown with their steps and the others are named`() = runTest {
        val orders = (1..5).map { "o$it" }
        val files = orders.indices.map { kept("h${it + 1}", "stop-after@commit#${it + 1}") }

        val report = report({ HastyDesk(database()) }) {
            for (order in orders) call("refund $order") { it.refund(order) }
            invariant("each order is refunded at most once") { desk -> assertEquals(desk.refunds().distinct(), desk.refunds()) }
        }

        assertEquals((1..3).map { "The history, stop-after@commit#$it:" }, report.lines().filter { it.startsWith("The history, ") }, report)
        for ((at, file) in files.withIndex()) {
            assertContains(report, "Broken rule: each order is refunded at most once. This is your rule. Its history is in $file\n")
            assertContains(report, "\nTo run it alone, change no code: KAIT_VERIFY_REPLAY=\"stop-after@commit#${at + 1}\" ")
        }
        assertContains(report, "\nPlayed first: 5 kept histories, of which 5 break a rule. Nothing else was searched.\n")
    }

    @Test
    fun `a kept history that cannot begin hides none that breaks a rule and is named below it`() = runTest {
        val gone = kept("a", "stop-after@commit#7")
        val twice = kept("b", "stop-after@commit#1")

        val report = report({ HastyDesk(database()) }, atMostOnce)

        assertContains(report.lines().first(), "Its history is in $twice")
        assertContains(report, "\nThe kept history $gone can no longer begin. It is \"stop-after@commit#7\", and the scenario has no commit#7. ")
        assertContains(report, "\nPlayed first: 2 kept histories, of which 1 breaks a rule. Nothing else was searched.\n")
    }

    @Test
    fun `a kept history of which nothing can be said takes no finding back`() = runTest {
        kept("a", "stop-after@commit#1")
        val unsaid = kept("b", "lost@commit#1")
        val databases = mutableListOf<DataSource>()

        // The first kept history is the third and the fourth process. From then on the desk has the database of the one that stopped.
        val report = report({ DeletingDesk(database().also { databases += it }.takeIf { databases.size < 5 } ?: databases[2]) }, cancelled)

        assertContains(report.lines().first(), "Broken rule: A stop changes nothing that a caller is told.")
        assertContains(report, "\nThe kept history $unsaid was played and cannot be judged: after a stop the application still uses the database of the process that stopped")
        assertContains(report, "\nPlayed first: 2 kept histories, of which 1 breaks a rule. Nothing else was searched.\n")
    }

    @Test
    fun `each kept history that cannot begin is named`() = runTest {
        val files = listOf(kept("a", "stop-after@commit#7"), kept("b", "lost@commit#8"))

        val report = report({ HastyDesk(database()) }, atMostOnce)

        assertTrue(report.startsWith("verifyEffects cannot search: the kept history ${files.first()} can no longer begin. "), report)
        assertContains(report, "\nThe kept history ${files.last()} can no longer begin. It is \"lost@commit#8\", and the scenario has no commit#8. ")
    }

    // ---- The histories of replay and of the environment variable ----

    private val nothingSearched = "KAIT_VERIFY_REPLAY is set, so nothing was searched. "

    @Test
    fun `each replayed history that breaks a rule is named, from the test and from the environment variable alike`() = runTest {
        val histories = arrayOf("stop-after@commit#1", "unsent@commit#1", "lost@commit#1")
        val report = replayed(*histories)

        assertEquals(
            "verifyEffects found a counterexample. Broken rule: an order is refunded at most once. This is your rule. " +
                "Replay it with replay = listOf(\"stop-after@commit#1\")",
            report.lines().first(),
        )
        assertContains(
            report,
            """
            Also broken, each in a history of its own:
            Broken rule: A commit that reports a failure misleads no caller. This is a rule of Kait. Replay it with replay = listOf("lost@commit#1")
            Found: The answer to commit#1 (INSERT INTO requests) was lost.
            """.trimIndent(),
        )
        val second = report.substringAfter("\nAlso broken, ")
        assertContains(second, "\nTo run it alone, change no code: KAIT_VERIFY_REPLAY=\"lost@commit#1\" ")
        assertContains(second, "\nThe history, lost@commit#1:\n  1. The caller calls \"refund\".\n")
        assertContains(second, "\nReplayed: 3 histories, of which 2 break a rule. Nothing else was searched.\nNot searched:\n")

        assertEquals(nothingSearched + report, named(*histories))
    }

    @Test
    fun `one replayed history that breaks a rule alone leaves the report as it is with one`() = runTest {
        val alone = replayed("lost@commit#1")
        assertEquals(
            "verifyEffects found a counterexample. Broken rule: A commit that reports a failure misleads no caller. This is a rule of Kait. " +
                "Replay it with replay = listOf(\"lost@commit#1\")\n" +
                "Found: The answer to commit#1 (INSERT INTO requests) was lost. After that \"refund\" was told \"The refund did not work.\". Without a " +
                "fault it is told \"refunded\".\n" +
                "Told at last: \"refund\" was told \"The refund did not work.\".\n" +
                "What to do: A commit that fails may have been carried out all the same, and the driver does not say which. Read your own row, or " +
                "the mark that the work was done, again on a new connection before anyone is told that it failed, and before anything is taken back " +
                "or made again.\n" +
                "Add  replay = listOf(\"lost@commit#1\")  to verifyEffects(...) and leave it there: it runs first, and the search goes on after it.\n" +
                "To run it alone, change no code: KAIT_VERIFY_REPLAY=\"lost@commit#1\" ./gradlew -p kait-test test --rerun --tests " +
                "\"SeveralKeptHistoriesTest.one replayed history that breaks a rule alone leaves the report as it is with one\"\n" +
                "The history, lost@commit#1:\n" +
                "  1. The caller calls \"refund\".\n" +
                "  2. The database carries out commit#1 (INSERT INTO requests).\n" +
                "  3. The answer to commit#1 is lost: the application sees an SQLException, and the process goes on [lost@commit#1].\n" +
                "  4. \"refund\" returns \"The refund did not work.\".\n" +
                "Only if that answer is true although the change was stored, because it says no more than that the outcome is not known, or because " +
                "the service took the change back, say so in the scenario: sameAnswer(\"refund\") { _, repeat -> repeat == \"The refund did not work.\" }\n" +
                "It was replayed; nothing else was searched.\n" +
                notSearched,
            alone,
        )
        assertEquals(3, built)

        assertEquals(alone, replayed("unsent@commit#1", "lost@commit#1"))
        built = 0
        assertEquals(alone, replayed("lost@commit#1", "lost@commit#1"))
        assertEquals(3, built, "the same history twice is played once")
        assertEquals(nothingSearched + alone, named("lost@commit#1", "unsent@commit#1"))
    }

    @Test
    fun `a replayed history that cannot begin hides none that breaks a rule, and each is named`() = runTest {
        val broken = replayed("stop-after@commit#7", "stop-after@commit#1")
        assertContains(broken.lines().first(), "Replay it with replay = listOf(\"stop-after@commit#1\")")
        assertContains(broken, "\nThe replayed history \"stop-after@commit#7\" does not happen any more: the scenario has no commit#7. ")
        assertContains(broken, "\nReplayed: 2 histories, of which 1 breaks a rule. Nothing else was searched.\n")

        val gone = replayed("stop-after@commit#7", "lost@commit#8")
        assertTrue(gone.startsWith("verifyEffects cannot search: the replayed history \"stop-after@commit#7\" does not happen any more: "), gone)
        assertContains(gone, "\nThe replayed history \"lost@commit#8\" does not happen any more: the scenario has no commit#8. ")

        val named = named("stop-after@commit#7", "lost@commit#8")
        assertTrue(named.startsWith("${nothingSearched}verifyEffects cannot search: KAIT_VERIFY_REPLAY names \"stop-after@commit#7\", and the scenario has no commit#7. "), named)
        assertContains(named, "\nKAIT_VERIFY_REPLAY names \"lost@commit#8\", and the scenario has no commit#8. ")
    }

    @Test
    fun `kept and replayed histories are played together, and one that is both is played once`() = runTest {
        val twice = kept("a", "stop-after@commit#1")

        val report = report({ hasty() }, listOf("stop-after@commit#1", "lost@commit#1"), null, atMostOnce)

        assertContains(report.lines().first(), "Its history is in $twice")
        assertContains(report, "\nAlso broken, each in a history of its own:\nBroken rule: A commit that reports a failure misleads no caller. ")
        assertContains(report, "\nPlayed first: 1 kept history and 1 of replay, of which 2 break a rule. Nothing else was searched.\n")
        assertEquals(2 + 2 + 1, built, "two without a fault, the stop with its two processes, and the lost answer")
    }

    @Test
    fun `a pass counts a history once that is named more than once`() = runTest {
        kept("a", "unsent@commit#1")
        val searched = pass(listOf("unsent@commit#1", "lost@commit#1", "lost@commit#1"), null)
        val faults = Regex("  ([0-9]+) of [0-9]+ with (?:one fault|two faults)").findAll(searched).sumOf { it.groupValues[1].toInt() }
        assertContains(searched, "\nverifyEffects: no counterexample found in ${1 + 1 + 1 + faults} histories of these kinds:\n  1 without a fault, 1 kept in ")
        assertContains(searched, "/histories, 1 replayed\n")
        assertFalse(" replayed\n" in pass(listOf("unsent@commit#1"), null), "it is the kept one")

        val alone = pass(emptyList(), "lost@commit#1, lost@commit#1")
        assertTrue(alone.startsWith("${nothingSearched}Only these ran: lost@commit#1. To search, "), alone)
        assertContains(alone, "\nverifyEffects: no counterexample in the 1 replayed history. ")
    }
}
