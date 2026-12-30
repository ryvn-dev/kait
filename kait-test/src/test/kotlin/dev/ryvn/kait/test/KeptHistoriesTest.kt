@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** `keep(dir)` of [verifyWrites]: the histories it finds and the promises of the application, as files. */
class KeptHistoriesTest {
    @TempDir
    lateinit var directory: Path

    private val folder: Path get() = directory.resolve("payouts")
    private val promises: Path get() = folder.resolve("promises.txt")

    private fun here(reason: String? = null, ci: Boolean = false, folders: UsedFolders = UsedFolders()) =
        Keeping(ci, reason, folders) { LocalDate.parse("2026-12-28") }

    private fun histories(of: Path = folder): List<Path> =
        of.resolve("histories").let { if (it.exists()) it.listDirectoryEntries().sortedBy { file -> file.name } else emptyList() }

    private fun history(name: String, text: String): Path =
        folder.resolve("histories").createDirectories().resolve(name).also { it.writeText(text) }

    /** Searches what [app] builds and returns what the search printed; every call is a process of its own. */
    private suspend fun search(
        keeping: Keeping = here(),
        dir: Path = folder,
        budget: Int = 40,
        replay: List<String> = emptyList(),
        replayVariable: String? = null,
        wrap: (ExecutionStore) -> ExecutionStore = { it },
        more: WriteScenario<Payouts>.() -> Unit = {},
        app: CrashTest.Process.() -> Payouts = { Payouts(store, system) },
    ): String {
        val printed = StringBuilder()
        verifyWritesIn(
            BaselineMode.Compare, { clock -> wrap(InMemoryExecutionStore(clock = clock)) }, { app() }, keyLifetime = 24.hours, replay = replay,
            budget = budget, print = { printed.appendLine(it) }, replayVariable = replayVariable, keeping = keeping,
        ) {
            keep(dir)
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            more()
        }
        return printed.toString()
    }

    /** Payouts that can also refund, which the scenario never does: only the settings show whether a refund is [approved]. */
    private fun CrashTest.Process.refunding(approved: Boolean = true) = Payouts(
        store, system,
        last = {
            tools {
                writeTool<Refund>(
                    "refund", "Refunds an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { refund, _ -> refund.order },
                    approval = if (approved) requireApproval({ _, _ -> "shop" }, { _, _ -> "acme" }, { _, _ -> "1" }, { _, _ -> true }, 1.hours) else null,
                ) { _, _, _ -> "refunded" }
            }
        },
    )

    private suspend fun failure(search: suspend () -> String): String = assertFailsWith<AssertionError> { search() }.message.orEmpty()

    private suspend fun refusal(search: suspend () -> String): String {
        val refused = assertFailsWith<KaitConfigurationException> { search() }
        assertEquals("KAIT-E258", refused.code)
        return refused.message.orEmpty()
    }

    // ---- A found history ----

    @Test
    fun `a found history becomes a file, is played first, and stays a test once the application is repaired`() = runTest {
        val found = failure { search { PayoutsAskingTooEarly(store, system) } }

        val file = histories().single()
        assertTrue(file.name.matches(Regex("[0-9a-f]{8}\\.txt")), file.name)
        assertContains(found.lines().first(), "Broken rule: A write stored as failed took no effect. This is a rule of Kait. Its history is in $file")
        assertContains(found, "\nCommit $file: from now on this test plays it first, before it searches, and passes once the application is repaired.\n")
        assertFalse("replay = listOf" in found, found)
        val kept = file.readText()
        val lines = kept.lines()
        assertEquals("# A history that broke a rule, kept by verifyWrites. Commit this file: the test plays it first in every run, before it searches.", lines[0])
        assertEquals("# Broken rule: A write stored as failed took no effect", lines[1])
        assertEquals("verifyWrites  late@act#1", lines[2])
        assertContains(kept, "The history, late@act#1:\n  1. The caller calls \"request\".\n")
        assertContains(found, kept.substringAfter("\n\n").trimEnd())
        assertFalse(promises.exists())

        val again = failure { search { PayoutsAskingTooEarly(store, system) } }
        assertContains(again, "It is kept as $file.")
        assertContains(again, "It was played first, as every kept history is; nothing else was searched.")
        assertEquals(listOf(file), histories())
        assertEquals(kept, file.readText())

        val repaired = search()
        assertContains(repaired, "  1 without a fault, 1 kept in ${folder.resolve("histories")}\n")
        val line = repaired.lines().single { it.startsWith("The kept history was played first and breaks no rule of this search any more: ${file.name} (late@act#1): \"request\" was told ") }
        assertTrue(line.endsWith(". That is what the callers are told now; whether it is right, the search does not know."), line)
        assertContains(repaired, "The promises of this application were written to $promises. Commit the file")
        assertContains(promises.readText(), "\nhistory  ${file.name.removeSuffix(".txt")}  kept\n")
        assertEquals(listOf(file), histories())
        assertContains(search(), "The promises in $promises hold: none changed.")
    }

    @Test
    fun `the same history has the same file in two folders, and other histories have others, so branches do not collide`() = runTest {
        val (one, two) = directory.resolve("one") to directory.resolve("two")
        failure { search(dir = one) { PayoutsAskingTooEarly(store, system) } }
        failure { search(dir = two) { PayoutsAskingTooEarly(store, system) } }

        assertEquals(histories(one).single().name, histories(two).single().name)
        assertEquals(histories(one).single().readText(), histories(two).single().readText())
        KeptFolder(two, VERIFY_WRITES, here()).keep("Another rule", "lost@act#1", listOf("The history:"))
        assertEquals(2, histories(two).size)
        histories(two).forEach { file -> assertFalse(directory.toString() in file.readText(), file.readText()) }

        val both = search(dir = two)
        assertContains(both, ", 2 kept in ")
        val line = both.lines().single { it.startsWith("The kept histories were played first and break no rule of this search any more: ") }
        histories(two).forEach { assertContains(line, "${it.name} (") }
    }

    @Test
    fun `two histories whose names would be alike both stay`() {
        val kept = KeptFolder(folder, VERIFY_WRITES, here())
        val first = kept.keep("A rule", "late@act#1", listOf("The history:")).file!!
        val text = first.readText()
        first.writeText("verifyWrites  lost@act#1\n")

        val second = kept.keep("A rule", "late@act#1", listOf("The history:")).file!!

        assertEquals(first.name.length + 1, second.name.length)
        assertEquals(text, second.readText())
        assertEquals(listOf("late@act#1", "lost@act#1"), kept.histories().map { it.replay }.sorted())
    }

    @Test
    fun `a history that a person wrote is played, under any name`() = runTest {
        history("the-late-payment.txt", "# From an incident.\r\n\r\nverifyWrites late@act#1\r\nand more words\r\n")
        history("README.md", "No history.")

        assertContains(search(), ", 1 kept in ")
        assertContains(failure { search { PayoutsAskingTooEarly(store, system) } }, "It is kept as ${folder.resolve("histories/the-late-payment.txt")}.")
        assertEquals(2, histories().size)
    }

    @Test
    fun `a kept history that cannot begin any more fails and names the event and the file`() = runTest {
        val file = history("gone.txt", "verifyWrites  late@act#7\n")

        val message = failure { search() }

        assertContains(message, "verifyWrites cannot search: the kept history $file can no longer begin. It is \"late@act#7\", and the scenario has no act#7. It has start-up#1, ")
        assertContains(message, "delete the file; the review sees that")
        assertFalse(promises.exists())
    }

    @Test
    fun `a kept file that is no history of this search is refused and names the file`() = runTest {
        for ((text, why) in listOf(
            "verifyWrites  sometime\n" to "\"sometime\" is no fault",
            "searchMoves  refund(order=o1)\n" to "its first line that is no comment is \"searchMoves  refund(order=o1)\", and this test plays lines that begin with \"verifyWrites\"",
            "verifyWrites\n" to "its first line that is no comment is \"verifyWrites\"",
            "# only this\n" to "it has no line but comments",
        )) {
            val file = history("odd.txt", text)
            val message = refusal { search() }
            assertContains(message, "The kept history $file was not played: ")
            assertContains(message, why)
        }
    }

    @Test
    fun `a history named by the variable is run alone, and kept when it breaks a rule`() = runTest {
        history("first.txt", "verifyWrites  lost@act#1\n")

        assertContains(search(replayVariable = "late@act#1"), "Only these ran: late@act#1.")
        assertFalse(promises.exists())
        failure { search(replayVariable = "late@act#1") { PayoutsAskingTooEarly(store, system) } }

        assertEquals(2, histories().size)
    }

    // ---- Where CI is set ----

    @Test
    fun `where CI is set nothing is written, and the report has the line to keep`() = runTest {
        val message = failure { search(here(ci = true)) { PayoutsAskingTooEarly(store, system) } }

        assertContains(message.lines().first(), "Replay it with replay = listOf(\"late@act#1\")")
        assertContains(message, "It was not kept, because CI is set and nothing is written there.")
        assertContains(message, "with this line:  verifyWrites  late@act#1\n")
        val absent = failure { search(here(ci = true)) }
        assertContains(absent, "verifyWrites: there is no $promises to compare with, and nothing is written where CI is set. Run this test on your machine")
        assertFalse(folder.exists())
    }

    @Test
    fun `where CI is set kept files are played and compared, and no change is accepted`() = runTest {
        val file = history("late.txt", "verifyWrites  late@act#1\n")
        search { refunding() }
        val written = promises.readText()

        assertContains(search(here(ci = true)) { refunding() }, "hold: none changed.")
        assertContains(failure { search(here(ci = true)) { PayoutsAskingTooEarly(store, system) } }, "It is kept as $file.")
        val message = failure { search(here("Ann decided it.", ci = true)) { refunding(approved = false) } }
        assertContains(message, "Do it on your machine: nothing is written where CI is set.")
        assertContains(failure { search(here(ci = true), budget = 0) { refunding() } }, "nothing was searched (budget = 0). Where CI is set, a test with keep(...) has to search.")
        assertEquals(written, promises.readText())
        assertEquals(listOf(file), histories())
    }

    @Test
    fun `CI is set by every value but none, false and 0`() {
        assertEquals(listOf(true, true, true, false, false, false, false), listOf("true", "1", "woodpecker", null, " ", "False", "0").map(::isCi))
    }

    // ---- The promises ----

    @Test
    fun `an approval that is gone fails, says so in words with the line, and is accepted only with a reason`() = runTest {
        search { refunding() }
        val before = promises.readText()
        val line = 1 + before.lines().indexOf("agent payouts  tool refund  approval  always")
        val open: CrashTest.Process.() -> Payouts = { refunding(approved = false) }

        val message = failure { search(app = open) }

        assertEquals(
            """
            verifyWrites: a promise of this application got looser: nobody has to approve "refund" any more.
              looser: nobody has to approve "refund" any more
                line $line of $promises:  agent payouts  tool refund  approval  always -> none
            What to do: undo the change of the code, unless somebody decided it. Then accept it with the reason, which the file keeps for the review:
              KAIT_VERIFY_ACCEPT="<who decided this, and why>" ./gradlew -p kait-test test --rerun --tests "KeptHistoriesTest.an approval that is gone fails, says so in words with the line, and is accepted only with a reason"
            That writes $promises; commit it with the change of the code.
            """.trimIndent(),
            message,
        )
        for (reason in listOf("yes", "ok", "1", "<who decided this, and why>")) {
            assertContains(failure { search(here(reason), app = open) }, "verifyWrites: Nothing was accepted: KAIT_VERIFY_ACCEPT is \"$reason\", which gives no reason")
        }
        assertEquals(before, promises.readText())

        val accepted = search(here("Finance decided it: refunds are 20 euros at most."), app = open)

        assertContains(accepted, "Accepted, because KAIT_VERIFY_ACCEPT is set, and written to $promises:\n  looser: nobody has to approve \"refund\" any more\n")
        assertContains(accepted, "It has 1 promise that was made looser, with the reason.")
        val after = promises.readText().lines()
        assertContains(after, "agent payouts  tool refund  approval  none")
        assertEquals(
            "accepted 2026-12-28 looser  agent payouts  tool refund  approval  always -> none  because \"Finance decided it: refunds are 20 euros at most.\"",
            after.last { it.isNotEmpty() },
        )
        assertContains(search(app = open), "hold: none changed. It has 1 promise that was made looser, with the reason.")
    }

    @Test
    fun `a counterexample that an approval was taken out for says so too`() = runTest {
        search()

        val message = failure { search { Payouts(store, system, approved = false) } }

        assertContains(message.lines().first(), "verifyWrites found a counterexample.")
        assertContains(
            message,
            "\nLook at this first. A promise of this application changed since $promises was written, which may be the cause:\n" +
                "  looser: nobody has to approve \"pay\" any more\n",
        )
        assertFalse("Look at this first" in failure { search { PayoutsAskingTooEarly(store, system) } })
    }

    @Test
    fun `a promise that gets tighter fails too, and needs no reason`() = runTest {
        search { refunding(approved = false) }

        val message = failure { search { refunding() } }
        assertContains(message.lines().first(), "verifyWrites: a promise of this application changed: a person has to approve every call of \"refund\" now.")
        assertContains(message, "KAIT_VERIFY_ACCEPT=yes ./gradlew -p kait-test test --rerun --tests \"KeptHistoriesTest.a promise that gets tighter fails too, and needs no reason\"")
        search(here("yes")) { refunding() }

        assertFalse("accepted 2026" in promises.readText())
        assertContains(search { refunding() }, "hold: none changed.")
    }

    @Test
    fun `a rule that is new passes and is said, one that is gone fails, and so does a write that is called repeatable`() = runTest {
        val ruled: WriteScenario<Payouts>.() -> Unit = { invariant("at most one payout is made") { assertTrue(system.effects.size <= 1) } }
        search()

        assertContains(search(more = ruled), "hold: none changed. Not in the file yet: rule  \"at most one payout is made\". To add it, run KAIT_VERIFY_ACCEPT=yes ")
        search(here("yes"), more = ruled)
        val gone = failure { search() }
        assertContains(gone.lines().first(), "got looser: the rule \"at most one payout is made\" is no longer checked.")
        val excused = failure { search(more = { ruled(); repeatable("pay") }) }
        assertContains(excused.lines().first(), "got looser: the rule \"The same business write is not made under two keys\" is checked now except for pay.")
        assertContains(excused, "searched -> \"searched except pay\"")
    }

    @Test
    fun `a kept history that was deleted is a looser promise`() = runTest {
        val file = history("late.txt", "verifyWrites  late@act#1\n")
        search()
        file.deleteExisting()

        val message = failure { search() }
        assertTrue(message.lines().first().endsWith("got looser: the file of the kept history \"late\" is not there. Restoring it settles this."), message)
        assertContains(
            message,
            "\nWhat to do: restore $file, such as from git, and this promise holds again. Accept the change only when somebody decided it, with the reason, " +
                "which the file keeps for the review:\n  KAIT_VERIFY_ACCEPT=\"<who decided this, and why>\" ",
        )
        assertFalse("undo the change" in message, message)

        history("late.txt", "verifyWrites  late@act#1\n")
        assertContains(search(), "hold: none changed.")

        file.deleteExisting()
        search(here("The bank answers at once since May, so no answer is late."))
        assertContains(promises.readText(), "looser  history  late  kept -> absent  because \"The bank answers")
    }

    @Test
    fun `a kept history that was deleted together with an approval asks for both to be put back`() = runTest {
        val file = history("late.txt", "verifyWrites  late@act#1\n")
        search { refunding() }
        file.deleteExisting()

        val message = failure { search { refunding(approved = false) } }

        assertContains(message.lines().first(), " In all 2 promises changed, 2 of them to looser.")
        assertFalse("settles this" in message, message)
        assertContains(message, "What to do: restore $file, such as from git, and this promise holds again. Undo the change of the code behind the rest. Accept the change only")
    }

    @Test
    fun `a line that no run produces is reported with its number, whoever wrote it`() = runTest {
        search()
        val written = promises.readText()
        for ((line, says) in listOf(
            "agent payouts  tool pay  approvall  always" to "no run has the setting approvall of \"pay\" that the file names; it was taken out, or written by hand or by another version of Kait",
            "agent desk  tool pay  writes  yes" to "no run has the agent \"desk\" that the file names",
            "fault  meteor  searched" to "no search has the fault \"meteor\" that the file names; delete the line if it was written by hand",
            "history  5c1e  kept" to "the file of the kept history \"5c1e\" is not there",
            "rule  \"money is conserved\"  searched" to "the rule \"money is conserved\" is no longer checked",
        )) {
            promises.writeText(written + line + "\n")
            val message = failure { search() }
            assertContains(message.lines().first(), says)
            assertContains(message, "    line ${written.lines().size} of $promises:  ")
        }
        promises.writeText(written.replace("approval  always", "approval  sometimes"))
        assertContains(failure { search() }, "tool pay  approval  sometimes -> always")
    }

    @Test
    fun `the comments of a person stay where they were when the file is written again`() = runTest {
        search { refunding() }
        val approval = "agent payouts  tool refund  approval  always"
        val counts = "agent payouts  tool refund  approval-counts  call"
        promises.writeText(
            promises.readText().replace("kait-promises 2", "# Owner: the payments team.\nkait-promises 2")
                .replace(approval, "# Ask finance before you touch this.\n#   Twice.\n$approval").replace(counts, "# Said of a line that goes.\n$counts") + "# The end.\n",
        )

        search(here("Finance decided it.")) { refunding(approved = false) }

        val lines = promises.readText().trimEnd().lines()
        assertEquals("# Owner: the payments team.", lines[1])
        assertEquals("kait-promises 2", lines[2])
        val at = lines.indexOf("agent payouts  tool refund  approval  none")
        assertEquals(listOf("# Ask finance before you touch this.", "#   Twice."), lines.subList(at - 2, at))
        assertEquals("# Said of a line that goes.", lines[at + 1])
        assertEquals("# The end.", lines.last())
        assertTrue(lines[lines.size - 2].startsWith("accepted 2026-12-28 looser"))
        assertEquals(1, lines.count { it.startsWith("# The promises of this application.") })
    }

    @Test
    fun `a folder that is renamed keeps its promises`() = runTest {
        search()
        val renamed = directory.resolve("payments")
        folder.moveTo(renamed)

        assertContains(search(dir = renamed), "hold: none changed.")
    }

    @Test
    fun `a run that searched nothing compares nothing`() = runTest {
        history("late.txt", "verifyWrites  late@act#1\n")

        val report = search(budget = 0)

        assertTrue(report.startsWith("Only the kept histories were played, and nothing was searched (budget = 0)."), report)
        assertContains(report, "no counterexample in the 1 replayed history.")
        assertContains(report, "The promises in $promises were not compared, because nothing was searched (budget = 0).")
        assertFalse(promises.exists())
    }

    @Test
    fun `a store without run records keeps histories, rules and faults, and says what is missing`() = runTest {
        val plain: (ExecutionStore) -> ExecutionStore = { object : ExecutionStore by it {} }

        assertContains(search(wrap = plain), "It has no settings of an agent. ")
        assertFalse(promises.readText().lines().any { it.startsWith("agent ") })
        assertContains(search(wrap = plain), "hold: none changed. It has no settings of an agent. ")

        promises.deleteExisting()
        search()
        assertContains(failure { search(wrap = plain) }, "the settings of the agent were not compared with $promises, because the configuration of the application was not read.")
    }

    @Test
    fun `a fault that a search did not come to because the time ran out is not gone`() {
        fun check(vararg faults: String, cut: Boolean) = KeptFolder(folder, VERIFY_WRITES, here())
            .check(Searched(listOf(everySetting()), null, WriteRules.all, faults.toList(), histories = 12, seed = 0, notSearched = emptyList(), cut = cut))
        check("late", "find-down", cut = false)

        assertContains(check("late", cut = true), "hold: none changed. The time ran out before the search tried find-down, so nothing is said about that.")
        val message = assertFailsWith<AssertionError> { check("late", cut = false) }.message.orEmpty()
        assertContains(message, "looser: the search no longer tries \"find-down\"")
    }

    // ---- One folder, two tests ----

    @Test
    fun `a folder that two tests of one run name is refused before anything is played or written`() = runTest {
        val run = UsedFolders()
        search(here(folders = run)) { refunding() }
        search(here(folders = run)) { refunding() }
        val written = promises.readText()

        val other = refusal { search(here(folders = run), more = { call("ask") { "asked" } }) }
        assertContains(other, "The folder $folder keeps the files of two tests: one is verifyWrites with call(\"request\"), call(\"approve\"), the other is ")
        assertContains(other, "such as keep(Path.of(\"$folder-2\")) in the second.")
        val alike = refusal { search(here(folders = run)) { refunding(approved = false) } }
        assertContains(alike, "in this run they do not promise the same, such as: agent payouts  tool refund  approval  always -> none.")
        assertEquals(written, promises.readText())
    }

    @Test
    fun `the promises of another search are refused, also when that ran in another process`() = runTest {
        search()
        promises.writeText("kait-promises 2\nfault  restart  searched\nrule  \"at most 100 is paid\"  searched\n")

        assertContains(refusal { search() }, "are those of a test with searchMoves, and this one uses verifyWrites.")
    }

    // ---- Beside the baseline of 0.3 ----

    @Test
    @Suppress("DEPRECATION")
    fun `a baseline that 0-3 wrote is still compared, beside the folder`() = runTest {
        val file = directory.resolve("kait-verify.json")
        file.writeText(javaClass.getResource("/baseline-0.3.json")!!.readText())

        val report = search(more = { baseline(file) })
        assertContains(report, "The baseline at $file matches: no rule left the search and no premise changed.")
        assertContains(report, "The promises of this application were written to")

        val changed = failure { search(more = { baseline(file) }) { refunding() } }
        assertContains(changed, "capability boundary: tools[refund] was added")
    }

    @Test
    fun `keep is said once`() {
        val writes = assertFailsWith<IllegalArgumentException> { WriteScenario<Unit>().apply { keep(folder); keep(folder) } }
        val moves = assertFailsWith<IllegalArgumentException> { MoveScenario<Unit>().apply { keep(folder); keep(folder) } }

        assertContains(writes.message.orEmpty(), "keep(...) is there twice")
        assertContains(moves.message.orEmpty(), "keep(...) is there twice")
    }
}
