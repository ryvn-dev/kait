@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `searchMoves(replay = ...)`: a sequence the search printed, kept as a test. */
class SearchMovesReplayTest {
    private val memory: suspend (java.time.Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) }

    /** What a desk keeps over a restart: what it paid back, and how many turns it started. */
    private class Paid {
        val amounts = mutableListOf<Int>()
        var turns = 0
    }

    /** A desk that pays back what each call asks, or with a [cap] no more than that on the order in all. */
    private class CapDesk(model: ChatModel, store: ExecutionStore, system: CountingSystem, private val paid: Paid, private val cap: Int?) {
        private val agent = createAgent {
            this.model = model
            executionStore = store
            tools {
                writeTool<Refund>("refund", "Refunds an order, or a part of it", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { refund, _, key ->
                    val pays = synchronized(paid) { (cap == null || paid.amounts.sum() + refund.amount <= cap).also { if (it) paid.amounts += refund.amount } }
                    if (pays) system.act(key, "refunded") else "Refused: the order would get more than $cap back."
                }
            }
        }

        suspend fun ask(request: String): String {
            val turn = synchronized(paid) { ++paid.turns }
            agent.start("Refund order o1.", runId = "$request-turn-$turn", owner = TurnOwner(principal = "shop", tenant = "acme"))
            return "asked"
        }
    }

    private suspend fun desk(cap: Int? = null, replay: List<String> = emptyList(), decides: Boolean = false, without: Set<MoveEvent> = emptySet()): MoveReport =
        searchMovesIn(memory, { CapDesk(model, store, system, kept { Paid() }, cap) }, seeds, replay = replay) {
            request { desk, n -> desk.ask("request-$n") }
            if (decides) approve { _ -> error("Nothing waits at this desk.") }
            rule(RULE, without) { held.sumOf { it.int("amount") } <= 100 }
        }

    private val seeds = mapOf("order" to listOf("o1"), "amount" to listOf(75))

    /** The lines of a report from the sequence it found to what to pass as replay. */
    private fun foundBlock(text: String): List<String> = text.lines().let { lines -> lines.subList(lines.indexOfFirst { it.startsWith("searchMoves: a sequence of") }, lines.indexOfFirst { "Keep it as a test" in it } + 1) }

    private fun replayOf(text: String): String = Regex("""replay = listOf\("(.*)"\)  to searchMoves""").find(text)!!.groupValues[1]

    @Test
    fun `a found sequence comes with what to pass, and the replay fails with the same steps and plays nothing else`() = runTest {
        val searched = desk()
        assertContains(searched.text, "     Keep it as a test: add  replay = listOf(\"$TWICE\")  to searchMoves(...). It then plays this sequence and nothing else.")
        assertEquals(TWICE, replayOf(searched.text))
        assertEquals(TWICE, searched.found.single().replay)

        val replayed = desk(replay = listOf(TWICE))

        assertTrue(replayed.failed)
        assertEquals(foundBlock(searched.text), foundBlock(replayed.text))
        assertEquals(1, replayed.played)
        assertContains(replayed.text, "Replayed: 1 sequence. Nothing else was searched, so this says nothing about any other sequence.")
        assertFalse("Sequences played" in replayed.text, replayed.text)
    }

    @Test
    fun `the replay passes once the application closes the gap`() = runTest {
        val replayed = desk(cap = 100, replay = listOf(TWICE))

        assertFalse(replayed.failed, replayed.text)
        assertEquals(emptyList(), replayed.found)
        assertContains(replayed.text, "searchMoves: the replayed sequence \"$TWICE\" breaks no rule:")
        assertContains(replayed.text, "refund answered: Refused: the order would get more than 100 back.")
        assertContains(replayed.text, "       The outside system holds: refund {\"order\":\"o1\",\"amount\":75}.")
    }

    @Test
    fun `the public function throws while the gap is there and returns once it is closed`() = runTest {
        suspend fun replay(cap: Int?) = searchMoves(memory, { CapDesk(model, store, system, kept { Paid() }, cap) }, seeds, replay = listOf(TWICE)) {
            request { desk, n -> desk.ask("request-$n") }
            rule(RULE) { held.sumOf { it.int("amount") } <= 100 }
        }

        assertContains(assertFailsWith<AssertionError> { replay(cap = null) }.message.orEmpty(), "searchMoves: a sequence of 2 moves breaks the rule \"$RULE\":")
        replay(cap = 100)
    }

    @Test
    fun `a replay that fits the application no longer fails and says which move`() = runTest {
        val renamed = desk(replay = listOf("pay_back(order=o1, amount=75) > $ONCE"))
        val otherValue = desk(replay = listOf("$ONCE > refund(order=o1, amount=500)"))
        val noApprove = desk(replay = listOf("$ONCE > approve"))
        val noRule = desk(decides = true, without = setOf(MoveEvent.Restart), replay = listOf("$ONCE > restart > $ONCE"))
        val empty = desk(replay = listOf(" "))

        for (report in listOf(renamed, otherValue, noApprove, noRule, empty)) {
            assertTrue(report.failed, report.text)
            assertContains(report.text, "does not fit the application any more: ")
            assertContains(report.text, "Take the sequence out of replay, or search again without replay for the one of today.")
        }
        assertContains(renamed.text, "its move 1, pay_back(order=o1, amount=75), is a call of a tool the application does not offer; it offers refund.")
        assertContains(otherValue.text, "its move 2, refund(order=o1, amount=500), is no call the seeds give for \"refund\"; they give $ONCE; refund(order=o1, amount=37); ")
        assertContains(noApprove.text, "its move 2, approve (the scenario has no approve { }), cannot happen.")
        assertContains(noRule.text, "its move 2, restart (every rule is without it), cannot happen.")
        assertContains(empty.text, "it is empty.")
    }

    @Test
    fun `a replayed move the application did not let happen is named, and the rules are checked on the rest`() = runTest {
        val replayed = desk(decides = true, replay = listOf("$ONCE > approve"))

        assertFalse(replayed.failed, replayed.text)
        assertContains(replayed.text, "     Its move approve could not happen: the application did not let the model make it, or the event had nothing to act on.")
    }

    @Test
    fun `a call is named with its values, and a value that could be taken for something else stands as JSON`() {
        val call = MoveCall("note", buildJsonObject { put("order", "o1"); put("amount", 75); put("id", "75"); put("text", "a > b + c (d)") })

        assertEquals("""note(order=o1, amount=75, id="75", text="a > b + c (d)")""", call.compact())
        assertEquals(listOf(call.compact(), "end-turn", "${call.compact()} + ${call.compact()}"), MoveSearch.splitOutside("${call.compact()} > end-turn > ${call.compact()} + ${call.compact()}", '>'))
        assertEquals(listOf(call.compact(), call.compact()), MoveSearch.splitOutside("${call.compact()} + ${call.compact()}", '+'))
        assertEquals("a \\\$b \\\"c\\\" \\\\", MoveSearch.kotlinText("a \$b \"c\" \\"))
    }

    private companion object {
        const val RULE = "an order gets no more than 100 back"
        const val ONCE = "refund(order=o1, amount=75)"
        const val TWICE = "$ONCE > $ONCE"
    }
}
