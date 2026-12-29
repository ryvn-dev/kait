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
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** A search of `searchMoves` in which nothing happened fails, unless the test says that nothing may happen. */
class SearchMovesNothingTest {
    private val memory: suspend (java.time.Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) }

    private enum class Desk { Closed, Waits, Forgets }

    /** A desk that refuses every refund, lets every refund wait for a person, or pays without telling the outside system. */
    private class NothingDesk(model: ChatModel, store: ExecutionStore, private val turns: MutableList<String>, private val kind: Desk) {
        private val agent = createAgent {
            this.model = model
            executionStore = store
            tools {
                writeTool<Refund>(
                    "refund", "Refunds an order, or a part of it",
                    allow = { _, _ -> if (kind == Desk.Closed) ToolDecision.Deny("The desk is closed.") else ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                    approval = requireApproval(
                        principal = { _, _ -> "shop" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" }, expiresIn = 1.hours,
                        onlyWhen = { _, _ -> kind == Desk.Waits },
                    ),
                ) { _, _, _ -> "refunded" }
            }
        }

        suspend fun ask(request: String): String {
            val turn = synchronized(turns) { turns += request; turns.size }
            agent.start("Refund order o1.", runId = "$request-turn-$turn", owner = TurnOwner(principal = "shop", tenant = "acme"))
            return "asked"
        }
    }

    private suspend fun search(kind: Desk, mayDoNothing: Boolean = false, replay: List<String> = emptyList(), decides: Boolean = false): MoveReport =
        searchMovesIn(
            memory, { NothingDesk(model, store, kept { mutableListOf() }, kind) }, mapOf("order" to listOf("o1"), "amount" to listOf(75)),
            depth = 2, replay = replay, mayDoNothing = mayDoNothing,
        ) {
            request { desk, n -> desk.ask("request-$n") }
            if (decides) approve { _ -> "Nobody is here." }
            rule("an order gets no more than 100 back") { held.sumOf { it.int("amount") } <= 100 }
        }

    @Test
    fun `a search in which no write took effect and none was stored fails and says so in its first sentence`() = runTest {
        for (kind in listOf(Desk.Closed, Desk.Waits)) {
            val report = search(kind)

            assertTrue(report.failed, report.text)
            assertEquals(emptyList(), report.found)
            assertTrue(report.text.startsWith("searchMoves checked nothing: in none of the ${report.played} sequences it played did a write take effect in the outside system, and none left a write of a tool in the store, so no rule had anything to look at."), report.text)
            assertContains(report.text, "If the application is meant to let nothing happen, pass mayDoNothing = true.")
            assertContains(report.text, "Sequences played, shortest first:")
            assertFalse("no sequence found that breaks a rule" in report.text, report.text)
        }
    }

    @Test
    fun `the public function throws it`() = runTest {
        val thrown = assertFailsWith<AssertionError> {
            searchMoves(memory, { NothingDesk(model, store, kept { mutableListOf() }, Desk.Closed) }, mapOf("order" to listOf("o1"), "amount" to listOf(75)), depth = 2) {
                request { desk, n -> desk.ask("request-$n") }
                rule("an order gets no more than 100 back") { held.sumOf { it.int("amount") } <= 100 }
            }
        }

        assertTrue(thrown.message.orEmpty().startsWith("searchMoves checked nothing: "), thrown.message)
        assertEquals(AssertionError::class.java, thrown.javaClass)
    }

    @Test
    fun `a test that says nothing may happen passes, and the report begins with that nothing happened`() = runTest {
        val report = search(Desk.Closed, mayDoNothing = true)

        assertFalse(report.failed, report.text)
        assertTrue(report.text.startsWith("searchMoves: nothing happened: in none of the ${report.played} sequences it played did a write take effect"), report.text)
        assertContains(report.text.lines().first(), "The test allows that (mayDoNothing = true).")
    }

    @Test
    fun `a stored write that took no effect is something a rule sees, so the search passes and says that nothing took effect`() = runTest {
        val report = search(Desk.Forgets)

        assertFalse(report.failed, report.text)
        assertContains(report.text, "searchMoves: no sequence found that breaks a rule")
        assertContains(report.text, "No sequence made an effect in the outside system: the store has writes of a tool, and none took effect.")
    }

    @Test
    fun `a replayed sequence of which no move could happen fails, and passes with its line when nothing may happen`() = runTest {
        val refused = search(Desk.Waits, decides = true, replay = listOf("restart > approve"))
        val allowed = search(Desk.Waits, decides = true, replay = listOf("restart > approve"), mayDoNothing = true)
        val some = search(Desk.Waits, decides = true, replay = listOf("refund(order=o1, amount=75) > restart > approve"))

        assertTrue(refused.failed, refused.text)
        assertTrue(refused.text.startsWith("searchMoves: the replayed sequence \"restart > approve\" checked nothing: none of its moves could happen. Its move approve was the first"), refused.text)
        assertFalse(allowed.failed, allowed.text)
        assertTrue(allowed.text.startsWith("searchMoves: nothing happened in the replayed sequence \"restart > approve\": none of its moves could happen"), allowed.text)
        assertFalse(some.failed, some.text)
        assertContains(some.text, "     Its move approve could not happen")
    }
}
