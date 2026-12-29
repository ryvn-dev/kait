@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `keep(dir)` of [searchMoves]: the sequences it finds and the promises of the application, as files. */
class KeptMovesTest {
    @TempDir
    lateinit var directory: Path

    private val folder: Path get() = directory.resolve("refunds")
    private val promises: Path get() = folder.resolve("promises.txt")

    private fun here(reason: String? = null, ci: Boolean = false, folders: UsedFolders = UsedFolders()) =
        Keeping(ci, reason, folders) { LocalDate.parse("2026-12-28") }

    private fun histories(): List<Path> = folder.resolve("histories").let { if (it.exists()) it.listDirectoryEntries() else emptyList() }

    /** What a desk keeps over a restart: what it paid back, and how many turns it started. */
    private class Books {
        val paid = mutableListOf<Int>()
        var turns = 0
    }

    /** A desk that pays back what each call asks, or with a [cap] no more than that on the order in all. */
    private class Desk(model: ChatModel, store: ExecutionStore, system: CountingSystem, private val books: Books, cap: Int?, tool: String) {
        private val agent = createAgent {
            this.model = model
            executionStore = store
            tools {
                writeTool<Refund>(tool, "Refunds an order", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { refund, _, key ->
                    if (cap != null && books.paid.sum() + refund.amount > cap) {
                        "Refused: the order would get more than $cap back."
                    } else {
                        books.paid += refund.amount
                        system.act(key, "refunded")
                    }
                }
            }
        }

        suspend fun ask(request: String): String {
            agent.start("Refund order o1.", runId = "$request-turn-${++books.turns}", owner = TurnOwner(principal = "shop", tenant = "acme"))
            return "asked"
        }
    }

    private suspend fun search(
        cap: Int? = 100,
        keeping: Keeping = here(),
        without: Set<MoveEvent> = emptySet(),
        replay: List<String> = emptyList(),
        tool: String = "refund",
        rule: String = RULE,
    ): MoveReport = searchMovesIn(
        { clock -> InMemoryExecutionStore(clock = clock) }, { Desk(model, store, system, kept { Books() }, cap, tool) },
        seeds = mapOf("order" to listOf("o1"), "amount" to listOf(75)), depth = 2, replay = replay, keeping = keeping,
    ) {
        keep(folder)
        request { desk, n -> desk.ask("request-$n") }
        rule(rule, without) { held.sumOf { it.int("amount") } <= 100 }
    }

    @Test
    fun `a found sequence becomes a file, is played first, and the search goes on after it once it holds`() = runTest {
        val found = search(cap = null)

        assertTrue(found.failed)
        val file = histories().single()
        assertContains(found.text, "     Commit $file: from now on this test plays it first, before it searches, and passes once the application is repaired.")
        assertFalse("replay = listOf" in found.text, found.text)
        val lines = file.readText().lines()
        assertEquals("# Broken rule: $RULE", lines[1])
        assertEquals("searchMoves  $TWICE", lines[2])
        assertContains(lines, "  1. The model calls refund {\"order\":\"o1\",\"amount\":75}.")

        val again = search(cap = null)
        assertTrue(again.failed)
        assertContains(again.text, "     It is kept as $file.")
        assertContains(again.text, "Played first: 1 kept sequence, of which 1 breaks a rule. Nothing was searched after that.")
        assertEquals(1, again.played)

        val repaired = search()
        assertFalse(repaired.failed, repaired.text)
        assertTrue(repaired.played > 10, repaired.text)
        assertContains(repaired.text, "Played first, from ${folder.resolve("histories")}: 1 kept sequence, and none breaks a rule any more: ${file.fileName} ($TWICE).\nThe promises of this application were written to $promises.")
        assertEquals(listOf(file), histories())
        assertContains(search().text, "The promises in $promises hold: none changed.")
        assertContains(search(keeping = here(ci = true)).text, "The promises in $promises hold: none changed.")
    }

    @Test
    fun `a kept sequence that no longer fits, or of which nothing can happen, fails and names the file and the move`() = runTest {
        val file = folder.resolve("histories").createDirectories().resolve("one.txt")

        file.writeText("searchMoves  pay_back(order=o1, amount=75)\n")
        val unfit = search()
        assertTrue(unfit.failed)
        assertContains(unfit.text, "searchMoves: the kept sequence \"pay_back(order=o1, amount=75)\" of $file does not fit the application any more: its move 1, pay_back(order=o1, amount=75), is a call of a tool")
        assertContains(unfit.text, "changed since it was kept. If that was on purpose, delete the file")

        file.writeText("searchMoves  restart > new-request\n")
        val idle = search()
        assertTrue(idle.failed)
        assertContains(idle.text, "searchMoves: the kept sequence \"restart > new-request\" of $file checked nothing: none of its moves could happen.")
        assertFalse(promises.exists())
    }

    @Test
    fun `an event that a rule is without makes the promise looser, and a changed tool is named`() = runTest {
        search()

        val without = assertFailsWith<AssertionError> { search(without = setOf(MoveEvent.Lost)) }.message.orEmpty()
        assertContains(without.lines().first(), "searchMoves: a promise of this application got looser: ")
        assertContains(without, "looser: the rule \"$RULE\" is checked now except for lost\n")
        assertContains(without, "looser: the search no longer tries \"lost\"\n")
        val renamed = assertFailsWith<AssertionError> { search(tool = "pay_back") }.message.orEmpty()
        assertContains(renamed, "looser: there is a new tool, \"pay_back\", and it writes\n    not in $promises:  agent refunds  tool pay_back  absent -> writes")
        assertContains(renamed, "tighter: the tool \"refund\" is gone\n")
        val otherTest = assertFailsWith<AssertionError> { search(rule = "an order is refunded once") }.message.orEmpty()
        assertContains(otherTest, "If another test keeps its files in $folder, pass a folder of its own to each.")
    }

    @Test
    fun `where CI is set a found sequence is printed as the line to keep`() = runTest {
        val report = search(cap = null, keeping = here(ci = true))

        assertContains(report.text, "It was not kept, because CI is set and nothing is written there.")
        assertContains(report.text, "with this line:  searchMoves  $TWICE\n")
        assertFalse(folder.exists())
    }

    @Test
    fun `replay plays the kept sequences too, and compares no promises`() = runTest {
        search(cap = null)

        val replayed = search(replay = listOf("refund(order=o1, amount=75)"))

        assertFalse(replayed.failed, replayed.text)
        assertContains(replayed.text, "Played first, from ${folder.resolve("histories")}: 1 kept sequence, and none breaks a rule any more: ${histories().single().fileName} ($TWICE).")
        assertContains(replayed.text, "The promises in $promises were not compared, because nothing was searched (only the sequences of replay were played).")
        assertFalse(promises.exists())
    }

    @Test
    fun `one folder for both searches is refused, in one run and in two`() = runTest {
        suspend fun writes(keeping: Keeping) = assertFailsWith<KaitConfigurationException> {
            verifyWritesIn(null, { clock -> InMemoryExecutionStore(clock = clock) }, { Payouts(store, system) }, budget = 12, replayVariable = null, keeping = keeping) {
                keep(folder)
                call("request") { it.request("p1") }
                call("approve") { it.approve("p1", by = "ann") }
                recover { it.recover() }
            }
        }.message.orEmpty()
        val run = UsedFolders()
        search(keeping = here(folders = run))

        assertContains(writes(here(folders = run)), "one is searchMoves with rule(\"$RULE\"), the other is verifyWrites with call(\"request\"), call(\"approve\").")
        assertContains(writes(here()), "are those of a test with searchMoves, and this one uses verifyWrites.")
    }

    private companion object {
        const val RULE = "an order gets no more than 100 back"
        const val TWICE = "refund(order=o1, amount=75) > refund(order=o1, amount=75)"
    }
}
